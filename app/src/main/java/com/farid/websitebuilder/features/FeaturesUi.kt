package com.farid.websitebuilder.features

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.text.Editable
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.farid.websitebuilder.R
import com.farid.websitebuilder.browser.WebViewProfiles
import com.farid.websitebuilder.chat.ChatSync
import com.farid.websitebuilder.chat.SessionStore
import com.farid.websitebuilder.core.App
import com.farid.websitebuilder.core.Prefs
import com.farid.websitebuilder.keys.KeyStore
import com.farid.websitebuilder.net.ModelCatalog
import com.farid.websitebuilder.net.ModelChoice
import com.farid.websitebuilder.net.ModelChoiceKind
import com.farid.websitebuilder.net.NoProviderAvailableException
import com.farid.websitebuilder.net.PartialStreamException
import com.farid.websitebuilder.net.Providers
import com.farid.websitebuilder.ui.SpaceStore
import com.farid.websitebuilder.ui.WorkingPanel
import com.farid.websitebuilder.ui.decodeSpacesStrict
import com.farid.websitebuilder.ui.encodeSpaces
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Dialog UI for the four feature slices (Broadcast compare, Notes,
 * Encrypted backup, Accounts). No extra tab: the side menu pinned
 * rows and the Settings dialog open these, UsageUi-style.
 *
 * Rules kept here, by construction:
 * - Broadcast is text-only through [App.broadcastChat] (Router.chat
 *   with a strict explicit pin), never AgentEngine: no tools, no
 *   chat history, no files leave the phone — only the typed prompt.
 *   The app itself never falls back to another lane, but a
 *   site-free pin is served by the site server, which may answer
 *   from a different upstream lane than the one requested — so
 *   each answer is labelled with the ACTUAL provider/model from
 *   the RoutedResult, with the requested target shown alongside
 *   when they differ. Targets run in parallel, each with its own
 *   deadline, and dismissing the dialog cancels them.
 * - Notes are owner-scoped (same owner-hash pattern as SpaceStore)
 *   and are never injected into any prompt.
 * - Backup files are passphrase-encrypted ([EncryptedBackup],
 *   which strips secret-named data itself); this layer never puts
 *   keys/tokens/cookies or project files into the payload, and
 *   pre-sanitizes before encrypting so a section the sanitizer
 *   would strip (e.g. a note containing secret-shaped text)
 *   aborts the export by name instead of silently going missing.
 *   Export and import share one size cap, so every backup this
 *   app writes is one it can read back. Restore merges
 *   notes/spaces/account-registry only — chats are
 *   never overwritten (tombstone/owner risk), settings metadata
 *   and chat titles ride along for reference only.
 * - Accounts is a metadata registry only: no credential is stored,
 *   switching is always manual (sign out + Google account picker),
 *   and a limit falls back to the user's own API key / free lane
 *   per [decideRoute] — never to another account automatically.
 *
 * English UI chrome (owner order, strings.xml); Bengali is used
 * for explanatory text. Programmatic Views, 360px-safe.
 */
object FeaturesUi {

    /** Dialogs currently open, so an account change can drop them. */
    private val openDialogs = mutableListOf<AlertDialog>()

    /** Running broadcast job, cancelled on dismiss/account change. */
    @Volatile
    private var broadcastJob: Job? = null

    // Pending encrypted-backup export text between the passphrase
    // dialog and the SAF/Downloads write. Ciphertext only — the
    // passphrase itself is wiped right after encrypt/decrypt.
    @Volatile
    private var pendingExportText: String? = null

    @Volatile
    private var pendingExportFileName: String? = null

    fun showBroadcast(activity: Activity) {
        if (!activityAlive(activity)) return
        runCatching { BroadcastDialog(activity).show() }
            .onFailure { toast(activity, "Broadcast could not be opened.") }
    }

    fun showNotes(activity: Activity) {
        if (!activityAlive(activity)) return
        runCatching { NotesDialog(activity).show() }
            .onFailure { toast(activity, "Notes could not be opened.") }
    }

    /**
     * [launchCreateDocument] receives the suggested file name and
     * must launch ACTION_CREATE_DOCUMENT (MainActivity owns the
     * launcher and forwards the result to [handleExportUri]);
     * [launchOpenDocument] launches ACTION_OPEN_DOCUMENT and
     * forwards to [handleImportUri].
     */
    fun showBackup(
        activity: Activity,
        launchCreateDocument: (String) -> Unit,
        launchOpenDocument: () -> Unit,
    ) {
        if (!activityAlive(activity)) return
        runCatching {
            BackupDialog(activity, launchCreateDocument, launchOpenDocument)
                .show()
        }.onFailure { toast(activity, "Backup could not be opened.") }
    }

    /**
     * Manual account switch hooks:
     * - [onSignOut] / [onSignIn] handle the app's own Google identity.
     * - [onOpenSession] performs a one-tap switch to a provider account's
     *   isolated WebView profile + preset URL.
     * - [onDeleteSessionProfile] cleans up that session's isolated WebView
     *   profile and per-profile cookie vault when the user deletes it.
     * This dialog never rotates or switches accounts automatically.
     */
    fun showAccounts(
        activity: Activity,
        onSignOut: () -> Unit,
        onSignIn: () -> Unit,
        onOpenSession: ((AccountSession) -> Unit)? = null,
        onDeleteSessionProfile: ((AccountSession) -> Unit)? = null,
        activeBrowserSessionId: String? = null,
    ) {
        if (!activityAlive(activity)) return
        runCatching {
            AccountsDialog(
                activity = activity,
                onSignOut = onSignOut,
                onSignIn = onSignIn,
                onOpenSession = onOpenSession,
                onDeleteSessionProfile = onDeleteSessionProfile,
                activeBrowserSessionId = activeBrowserSessionId,
            ).show()
        }.onFailure { toast(activity, "Accounts could not be opened.") }
    }

    /** Resolves a saved provider session id from its deterministic WebView profile name. */
    fun findSessionIdByProfile(context: Context, profileName: String): String? =
        runCatching {
            FeatureStores.loadRegistry(context)
                ?.listSorted()
                ?.firstOrNull { MultiAccountPresets.profileNameFor(it) == profileName }
                ?.id
        }.getOrNull()

    /** SAF create-document result for a pending backup export. */
    fun handleExportUri(activity: Activity, uri: Uri?) {
        val text = pendingExportText
        pendingExportText = null
        pendingExportFileName = null
        if (uri == null) return // user backed out of the picker
        if (text == null) {
            toast(
                activity,
                "Backup was not saved (the app restarted while " +
                    "picking). Please export again.",
            )
            return
        }
        val appContext = activity.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            val ok = runCatching {
                appContext.contentResolver.openOutputStream(uri, "wt")
                    ?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                    ?: throw IOException("Could not open the chosen file.")
            }.isSuccess
            withContext(Dispatchers.Main) {
                if (!activityAlive(activity)) return@withContext
                toast(
                    activity,
                    if (ok) {
                        "Encrypted backup saved."
                    } else {
                        "Backup could not be saved to that file."
                    },
                )
            }
        }
    }

    /** SAF open-document result for a backup import. */
    fun handleImportUri(
        activity: Activity,
        uri: Uri?,
        launchCreateDocument: (String) -> Unit,
        launchOpenDocument: () -> Unit,
    ) {
        if (uri == null) return // user backed out of the picker
        if (!activityAlive(activity)) return
        BackupDialog(activity, launchCreateDocument, launchOpenDocument)
            .startImport(uri)
    }

    /**
     * Account changed: drop every open feature dialog (they hold
     * the previous account's notes/registry view), cancel any
     * running broadcast, and forget pending backup state. Stored
     * notes/spaces are owner-scoped and re-read under the new
     * account on next open; the account registry is device-level
     * metadata and re-records the new signed-in account then.
     */
    fun onAccountChanged() {
        broadcastJob?.cancel()
        broadcastJob = null
        pendingExportText = null
        pendingExportFileName = null
        val dialogs = openDialogs.toList()
        openDialogs.clear()
        dialogs.forEach { dialog ->
            runCatching { dialog.dismiss() }
        }
    }

    internal fun track(
        dialog: AlertDialog,
        onDismiss: () -> Unit = {},
    ): AlertDialog {
        openDialogs.add(dialog)
        dialog.setOnDismissListener {
            openDialogs.remove(dialog)
            onDismiss()
        }
        return dialog
    }

    internal fun setBroadcastJob(job: Job?) {
        broadcastJob = job
    }

    internal fun setPendingExport(text: String?, fileName: String?) {
        pendingExportText = text
        pendingExportFileName = fileName
    }

    internal fun pendingExport(): Pair<String?, String?> =
        pendingExportText to pendingExportFileName
}

// ---------------------------------------------------------------- stores

/**
 * Persistence for notes + account registry. Notes are owner-scoped
 * exactly like ui/SpaceStore: the key carries the signed-in
 * account's owner hash (or "local" signed out), resolved per call,
 * so one account's notes never show under another. The account
 * registry is device-level metadata (labels only, no credentials)
 * because its whole job is remembering the accounts the user
 * switches between manually.
 */
private object FeatureStores {

    private const val NOTES_PREFS = "features_notes"
    private const val ACCOUNTS_PREFS = "features_accounts"
    private const val KEY_REGISTRY = "registry_v1"
    private const val KEY_GOOGLE_OWNER_PREFIX = "google_owner_session_"

    // Must stay in sync with ui/SpaceStore's private constants:
    // backup restore merges into the same stored spaces value.
    const val SPACES_PREFS = "side_menu"
    const val KEY_SPACES = "spaces_json"

    fun ownerSuffix(): String =
        ChatSync.currentOwnerHashOrNull()
            ?.takeIf { it.isNotBlank() } ?: "local"

    private fun notesKey(owner: String): String = "notes_json_$owner"

    /** Loaded notes store, or null when the stored value is corrupt. */
    fun loadNotes(context: Context, owner: String): NotesStore? {
        val raw = context.applicationContext
            .getSharedPreferences(NOTES_PREFS, Context.MODE_PRIVATE)
            .getString(notesKey(owner), null)
        if (raw.isNullOrBlank()) return NotesStore()
        // Strict: any row lenient decode would drop/truncate makes
        // the stored value corrupt — caller must refuse to
        // overwrite it (raw stays for recovery / explicit reset).
        return NotesStore.deserializeStrict(raw)
    }

    fun saveNotes(context: Context, owner: String, store: NotesStore): Boolean =
        context.applicationContext
            .getSharedPreferences(NOTES_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(notesKey(owner), store.serialize())
            .commit()

    fun resetNotes(context: Context, owner: String): Boolean =
        context.applicationContext
            .getSharedPreferences(NOTES_PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(notesKey(owner))
            .commit()

    /** Loaded registry, or null when the stored value is corrupt. */
    fun loadRegistry(context: Context): MultiAccountRegistry? {
        val raw = context.applicationContext
            .getSharedPreferences(ACCOUNTS_PREFS, Context.MODE_PRIVATE)
            .getString(KEY_REGISTRY, null)
        if (raw.isNullOrBlank()) return MultiAccountRegistry()
        return MultiAccountCodec.decode(raw)
    }

    fun saveRegistry(
        context: Context,
        registry: MultiAccountRegistry,
    ): Boolean = runCatching {
        context.applicationContext
            .getSharedPreferences(ACCOUNTS_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_REGISTRY, MultiAccountCodec.encode(registry))
            .commit()
    }.getOrDefault(false)

    fun resetRegistry(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(ACCOUNTS_PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_REGISTRY)
            .commit()

    /**
     * Stable owner-hash -> AccountSession.id mapping for the app's own
     * Firebase/Google identity rows. Prevents duplicate rows after rename
     * and prevents two emails with the same masked prefix from colliding.
     */
    fun googleSessionIdForOwner(context: Context, ownerHash: String): String? =
        context.applicationContext
            .getSharedPreferences(ACCOUNTS_PREFS, Context.MODE_PRIVATE)
            .getString(KEY_GOOGLE_OWNER_PREFIX + ownerHash, null)
            ?.takeIf { it.isNotBlank() }

    fun bindGoogleOwnerToSession(
        context: Context,
        ownerHash: String,
        sessionId: String,
    ) {
        context.applicationContext
            .getSharedPreferences(ACCOUNTS_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_GOOGLE_OWNER_PREFIX + ownerHash, sessionId)
            .apply()
    }

    fun clearGoogleOwnerBinding(context: Context, ownerHash: String) {
        context.applicationContext
            .getSharedPreferences(ACCOUNTS_PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_GOOGLE_OWNER_PREFIX + ownerHash)
            .apply()
    }
}

// ---------------------------------------------------------------- helpers

private fun activityAlive(activity: Activity): Boolean =
    !activity.isFinishing && !activity.isDestroyed

private fun toast(context: Context, message: String) {
    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
}

/** Small view factory shared by the four dialogs (UsageUi style). */
private class Ui(private val activity: Activity) {

    fun color(resId: Int): Int = ContextCompat.getColor(activity, resId)
    val textPrimary: Int get() = color(R.color.text_primary)
    val textSecondary: Int get() = color(R.color.text_secondary)
    val surfaceContainer: Int get() = color(R.color.surface_container)
    val primary: Int get() = color(R.color.primary)
    val success: Int get() = color(R.color.success)
    val warning: Int get() = color(R.color.warning)
    val error: Int get() = color(R.color.error)

    fun dp(value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()

    fun matchWrap(topDp: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(topDp) }

    fun label(
        text: String,
        sizeSp: Float = 14f,
        color: Int = textPrimary,
        bold: Boolean = false,
    ): TextView = TextView(activity).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setLineSpacing(dp(2).toFloat(), 1f)
    }

    fun card(topDp: Int = 10): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(16).toFloat()
            setColor(color(R.color.card_surface))
            setStroke(dp(1), color(R.color.card_border))
        }
        setPadding(dp(12), dp(12), dp(12), dp(12))
        layoutParams = matchWrap(topDp)
    }

    fun innerCard(topDp: Int = 6): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = ContextCompat.getDrawable(activity, R.drawable.bg_card_inner)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        layoutParams = matchWrap(topDp)
    }

    fun badgeUnlimited(text: String): TextView = TextView(activity).apply {
        this.text = text
        textSize = 12f
        setTextColor(color(R.color.badge_unlimited_text))
        setTypeface(typeface, Typeface.BOLD)
        background = ContextCompat.getDrawable(activity, R.drawable.bg_badge_unlimited)
        setPadding(dp(12), dp(4), dp(12), dp(4))
        gravity = Gravity.CENTER_VERTICAL
        maxLines = 1
    }

    fun pillPrimaryButton(text: String, onClick: () -> Unit): TextView =
        TextView(activity).apply {
            this.text = text
            textSize = 14f
            setTextColor(color(R.color.pill_primary_text))
            setTypeface(typeface, Typeface.BOLD)
            background = ContextCompat.getDrawable(activity, R.drawable.bg_pill_primary)
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            isClickable = true
            isFocusable = true
            maxLines = 1
            setOnClickListener { onClick() }
        }

    fun pillSecondaryButton(
        labelText: String,
        count: Int? = null,
        onClick: () -> Unit,
    ): TextView = TextView(activity).apply {
        text = if (count != null) {
            val full = "$labelText $count"
            SpannableString(full).apply {
                setSpan(
                    ForegroundColorSpan(color(R.color.pill_secondary_count)),
                    labelText.length + 1,
                    full.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        } else {
            labelText
        }
        textSize = 13f
        setTextColor(color(R.color.pill_secondary_text))
        setTypeface(typeface, Typeface.NORMAL)
        background = ContextCompat.getDrawable(activity, R.drawable.bg_pill_secondary)
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setPadding(dp(14), dp(6), dp(14), dp(6))
        isClickable = true
        isFocusable = true
        maxLines = 1
        setOnClickListener { onClick() }
    }

    fun textLinkButton(text: String, onClick: () -> Unit): TextView =
        TextView(activity).apply {
            this.text = text
            textSize = 13f
            setTextColor(color(R.color.text_link))
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            isClickable = true
            isFocusable = true
            maxLines = 1
            setOnClickListener { onClick() }
        }

    fun button(text: String, onClick: () -> Unit): Button =
        Button(activity).apply {
            this.text = text
            isAllCaps = false
            textSize = 13f
            setTextColor(color(R.color.pill_secondary_text))
            setTypeface(typeface, Typeface.BOLD)
            background = ContextCompat.getDrawable(activity, R.drawable.bg_pill_secondary)
            backgroundTintList = null
            setPadding(dp(14), dp(8), dp(14), dp(8))
            minHeight = dp(48)
            setOnClickListener { onClick() }
        }

    fun edit(
        hint: String,
        singleLine: Boolean = true,
        minLines: Int = 1,
        password: Boolean = false,
    ): EditText = EditText(activity).apply {
        this.hint = hint
        textSize = 15f
        setTextColor(textPrimary)
        setHintTextColor(textSecondary)
        setSingleLine(singleLine)
        if (!singleLine) {
            this.minLines = minLines
            gravity = Gravity.TOP or Gravity.START
        }
        inputType = if (password) {
            InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD
        } else if (singleLine) {
            InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        } else {
            InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        setPadding(dp(10), dp(10), dp(10), dp(10))
    }

    fun rootScroll(content: LinearLayout): ScrollView =
        ScrollView(activity).apply { addView(content) }

    fun contentRoot(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(14), dp(18), dp(10))
    }

    /** Non-cancelable progress dialog for encrypt/decrypt/restore. */
    fun progressDialog(message: String): AlertDialog {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
            addView(ProgressBar(activity))
            addView(
                label(message, 14f, textSecondary).apply {
                    setPaddingRelative(dp(14), 0, 0, 0)
                },
            )
        }
        return AlertDialog.Builder(activity)
            .setView(row)
            .setCancelable(false)
            .show()
    }

    fun messageDialog(title: String, message: String) {
        if (!activityAlive(activity)) return
        FeaturesUi.track(
            AlertDialog.Builder(activity)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("OK", null)
                .show(),
        )
    }

    fun confirmDialog(
        title: String,
        message: String,
        confirmText: String,
        onConfirm: () -> Unit,
    ) {
        if (!activityAlive(activity)) return
        FeaturesUi.track(
            AlertDialog.Builder(activity)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(confirmText) { _, _ -> onConfirm() }
                .setNegativeButton("Cancel", null)
                .show(),
        )
    }
}

/** FLAG_SECURE so a passphrase never lands in screenshots/recents.
 * Must be applied BEFORE show(): after show() a recents thumbnail
 * or screenshot could already have captured the window. */
private fun AlertDialog.secureWindow(): AlertDialog {
    window?.setFlags(
        WindowManager.LayoutParams.FLAG_SECURE,
        WindowManager.LayoutParams.FLAG_SECURE,
    )
    return this
}

// ------------------------------------------------------------- broadcast

/**
 * Broadcast compare: one text-only prompt to 2–4 chosen targets in
 * parallel. Strict explicit pin per target (App.broadcastChat): the
 * app never falls back to another lane. A site-free pin, however,
 * is served by the site server, which may answer from a different
 * upstream lane than requested — so cards are labelled with the
 * ACTUAL provider/model from the RoutedResult, never the pin alone.
 */
private class BroadcastDialog(private val activity: Activity) {

    private val ui = Ui(activity)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val choices: List<ModelChoice> = ModelCatalog.choices()
        .filter {
            it.kind == ModelChoiceKind.FREE || it.kind == ModelChoiceKind.OWN
        }
    private val selected = LinkedHashMap<String, ModelChoice>()
    private val checkBoxes = mutableMapOf<String, CheckBox>()
    private var sending = false

    private lateinit var promptInput: EditText
    private lateinit var warningLabel: TextView
    private lateinit var countLabel: TextView
    private lateinit var resultsRoot: LinearLayout
    private lateinit var summaryLabel: TextView
    private var dialog: AlertDialog? = null

    private fun targetId(choice: ModelChoice): String =
        (choice.ref?.providerId ?: "") + "|" + (choice.ref?.model ?: "")

    fun show() {
        val content = ui.contentRoot()
        content.addView(
            ui.label(
                "একই প্রশ্ন ২–৪টি মডেলে পাঠিয়ে উত্তরগুলো পাশাপাশি " +
                    "তুলনা করুন। শুধু লেখা প্রশ্নটাই যাবে — কোনো ফাইল, " +
                    "চ্যাটের ইতিহাস বা টুল যাবে না। অ্যাপ নিজে থেকে " +
                    "অন্য মডেলে যাবে না।\n\n" +
                    "তবে site-এর free lane (server দিয়ে যাওয়া) " +
                    "মাঝে মাঝে বেছে নেওয়া lane-এর বদলে অন্য lane " +
                    "দিয়ে উত্তর দিতে পারে। তাই প্রতিটি কার্ডে যে " +
                    "provider/model সত্যিই উত্তর দিয়েছে, সেটাই বড় " +
                    "করে দেখানো হবে — বেছে নেওয়াটা আলাদা হলে নিচে " +
                    "\"Requested\" লিখে থাকবে।",
                13f,
                ui.textSecondary,
            ),
            ui.matchWrap(),
        )
        promptInput = ui.edit(
            "Write your question…",
            singleLine = false,
            minLines = 3,
        )
        content.addView(promptInput, ui.matchWrap(topDp = 10))

        countLabel = ui.label(
            "Choose ${BroadcastCompare.MIN_TARGETS}–" +
                "${BroadcastCompare.MAX_TARGETS} targets",
            14f,
            ui.textPrimary,
            bold = true,
        )
        content.addView(countLabel, ui.matchWrap(topDp = 14))

        var lastKind: ModelChoiceKind? = null
        for (choice in choices) {
            if (choice.kind != lastKind) {
                lastKind = choice.kind
                content.addView(
                    ui.label(
                        if (choice.kind == ModelChoiceKind.FREE) {
                            "Free lanes"
                        } else {
                            "Your API keys"
                        },
                        13f,
                        ui.primary,
                        bold = true,
                    ),
                    ui.matchWrap(topDp = 10),
                )
            }
            val id = targetId(choice)
            val checkBox = CheckBox(activity).apply {
                text = choice.title
                textSize = 14f
                setTextColor(ui.textPrimary)
                minHeight = ui.dp(48)
                setOnCheckedChangeListener { _, isChecked ->
                    onTargetToggled(choice, isChecked)
                }
            }
            checkBoxes[id] = checkBox
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }
            row.addView(checkBox, ui.matchWrap())
            row.addView(
                ui.label(choice.detail, 11f, ui.textSecondary).apply {
                    setPaddingRelative(ui.dp(36), 0, 0, ui.dp(4))
                },
                ui.matchWrap(),
            )
            content.addView(row, ui.matchWrap())
        }

        warningLabel = ui.label("", 13f, ui.warning)
        content.addView(warningLabel, ui.matchWrap(topDp = 8))

        summaryLabel = ui.label("", 13f, ui.textSecondary)
        content.addView(summaryLabel, ui.matchWrap(topDp = 8))

        resultsRoot = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(resultsRoot, ui.matchWrap())

        val shown = AlertDialog.Builder(activity)
            .setTitle("Broadcast compare")
            .setView(ui.rootScroll(content))
            .setPositiveButton("Send", null)
            .setNegativeButton("Close", null)
            .show()
        dialog = shown
        FeaturesUi.track(shown) {
            // Dismiss cancels every in-flight target.
            scope.cancel()
            FeaturesUi.setBroadcastJob(null)
        }
        shown.getButton(AlertDialog.BUTTON_POSITIVE)
            ?.setOnClickListener { send() }
        updateSelectionUi()
    }

    private fun onTargetToggled(choice: ModelChoice, isChecked: Boolean) {
        val id = targetId(choice)
        if (isChecked) {
            if (selected.size >= BroadcastCompare.MAX_TARGETS) {
                checkBoxes[id]?.isChecked = false
                toast(
                    activity,
                    "একবারে সর্বোচ্চ ${BroadcastCompare.MAX_TARGETS}টি " +
                        "গন্তব্যে পাঠানো যাবে।",
                )
                return
            }
            selected[id] = choice
        } else {
            selected.remove(id)
        }
        updateSelectionUi()
    }

    private fun updateSelectionUi() {
        if (!::countLabel.isInitialized) return
        countLabel.text = "Choose ${BroadcastCompare.MIN_TARGETS}–" +
            "${BroadcastCompare.MAX_TARGETS} targets " +
            "(${selected.size} chosen)"
        val warnings = mutableListOf<String>()
        val chosen = selected.values.toList()
        // Duplicate warnings: same provider shares one quota/limit;
        // the same lane via server + direct is one lane twice.
        val byProvider = chosen.groupBy { it.ref?.providerId }
        if (byProvider.values.any { it.size > 1 }) {
            warnings += "একই provider একাধিকবার বেছে নিয়েছেন — " +
                "তারা একই quota/limit ভাগ করে।"
        }
        val baseTitles = chosen.map { it.title.removeSuffix(" · direct") }
        if (baseTitles.distinct().size != baseTitles.size) {
            warnings += "একই lane দুইভাবে (server + direct) বেছে " +
                "নিয়েছেন — উত্তর প্রায় একই হতে পারে।"
        }
        if (chosen.any {
                it.detail.contains("caution", ignoreCase = true) ||
                    it.detail.contains("train", ignoreCase = true)
            }
        ) {
            warnings += "সতর্কতা: বেছে নেওয়া কোনো lane আপনার প্রশ্ন " +
                "training-এ ব্যবহার করতে পারে (caution lane)। " +
                "গোপন কিছু পাঠাবেন না।"
        }
        warningLabel.text = warnings.joinToString("\n")
        warningLabel.visibility =
            if (warnings.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun send() {
        if (sending) return
        val prompt = promptInput.text.toString()
        BroadcastCompare.promptErrorBn(prompt)?.let {
            toast(activity, it)
            return
        }
        val targets = selected.values.map { choice ->
            BroadcastTarget(
                id = targetId(choice),
                label = choice.title,
                kind = if (choice.kind == ModelChoiceKind.OWN) {
                    BroadcastKind.API_KEY
                } else {
                    BroadcastKind.MODEL
                },
            )
        }
        val validation = BroadcastCompare.validateTargets(targets)
        if (!validation.ok) {
            toast(activity, validation.errorBn ?: "গন্তব্য ঠিক নেই।")
            return
        }
        val capped = BroadcastCompare.capPrompt(prompt)
        val chosen = validation.targets.mapNotNull { target ->
            selected[target.id]?.let { target to it }
        }
        sending = true
        dialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = false
        summaryLabel.text = "Sending to ${chosen.size} targets…"
        resultsRoot.removeAllViews()
        val cards = LinkedHashMap<String, LinearLayout>()
        for ((target, _) in chosen) {
            val card = ui.card()
            card.addView(
                ui.label(target.label, 14f, ui.textPrimary, bold = true),
            )
            card.addView(
                ui.label("Waiting…", 13f, ui.textSecondary),
                ui.matchWrap(topDp = 4),
            )
            resultsRoot.addView(card)
            cards[target.id] = card
        }
        val results = mutableListOf<BroadcastResult>()
        val job = scope.launch {
            // Parallel targets; each updates its own card as it
            // lands, the summary waits for all of them.
            val children = chosen.map { (target, choice) ->
                launch {
                    val result = runTarget(target, choice, capped)
                    synchronized(results) { results.add(result) }
                    cards[target.id]?.let { renderResult(it, target, result) }
                }
            }
            children.forEach { it.join() }
            sending = false
            dialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = true
            val ordered = chosen.mapNotNull { (target, _) ->
                synchronized(results) {
                    results.firstOrNull { it.targetId == target.id }
                }
            }
            val summary = BroadcastCompare.summarize(ordered)
            summaryLabel.text =
                BroadcastCompare.formatSummaryBn(summary)
            FeaturesUi.setBroadcastJob(null)
        }
        FeaturesUi.setBroadcastJob(job)
    }

    private suspend fun runTarget(
        target: BroadcastTarget,
        choice: ModelChoice,
        prompt: String,
    ): BroadcastResult {
        val ref = choice.ref
            ?: return BroadcastResult(
                targetId = target.id,
                label = target.label,
                text = "",
                ok = false,
                error = "This target is not available.",
                latencyMs = 0L,
            )
        val startedAt = System.currentTimeMillis()
        return try {
            // Per-target deadline 75s inside the Router, 80s
            // backstop here; dismiss cancels the whole scope.
            val routed = withTimeoutOrNull(80_000L) {
                App.broadcastChat(prompt, ref, deadlineMs = 75_000L)
            } ?: return BroadcastResult(
                targetId = target.id,
                label = target.label,
                text = "",
                ok = false,
                error = "সময় শেষ (75 সেকেন্ড) — উত্তর আসেনি।",
                latencyMs = System.currentTimeMillis() - startedAt,
            )
            val actualLabel = Providers.modelLabel(
                routed.providerId,
                routed.model,
            )
            val text = routed.result.content
            if (text.isBlank()) {
                BroadcastResult(
                    targetId = target.id,
                    label = actualLabel,
                    text = "",
                    ok = false,
                    error = "খালি উত্তর এসেছে।",
                    latencyMs = System.currentTimeMillis() - startedAt,
                )
            } else {
                val caution = if (routed.trainsOnPrompts) {
                    "\n⚠ Caution lane — may train on prompts."
                } else {
                    ""
                }
                // Cap what lands in the card: an unbounded answer
                // in a selectable TextView can jank/OOM the dialog.
                val truncated = text.length > MAX_ANSWER_CHARS
                val shown = if (truncated) {
                    text.take(MAX_ANSWER_CHARS).let { cut ->
                        // Never split a surrogate pair at the cut.
                        if (cut.lastOrNull()?.isHighSurrogate() == true) {
                            cut.dropLast(1)
                        } else {
                            cut
                        }
                    }
                } else {
                    text
                }
                val truncationNote = if (truncated) {
                    "\n\n[উত্তরটি অনেক বড় ছিল — প্রথম " +
                        "$MAX_ANSWER_CHARS অক্ষর দেখানো হচ্ছে, " +
                        "বাকিটা কেটে দেওয়া হয়েছে।]"
                } else {
                    ""
                }
                BroadcastResult(
                    targetId = target.id,
                    // Label with the ACTUAL provider/model that
                    // answered, never just the requested target.
                    label = actualLabel,
                    text = shown + truncationNote + caution +
                        "\n\n— ${routed.providerId} · ${routed.model}",
                    ok = true,
                    error = null,
                    latencyMs = System.currentTimeMillis() - startedAt,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val trains = when (e) {
                is NoProviderAvailableException -> e.trainsOnPrompts
                is PartialStreamException -> e.trainsOnPrompts
                else -> false
            }
            val message = e.message?.trim()?.take(300)
                ?.takeIf { it.isNotEmpty() } ?: "উত্তর পাওয়া যায়নি।"
            BroadcastResult(
                targetId = target.id,
                label = target.label,
                text = "",
                ok = false,
                error = message + if (trains) {
                    "\n⚠ A caution lane was sent this prompt " +
                        "(may train on prompts)."
                } else {
                    ""
                },
                latencyMs = System.currentTimeMillis() - startedAt,
            )
        }
    }

    private fun renderResult(
        card: LinearLayout,
        target: BroadcastTarget,
        result: BroadcastResult,
    ) {
        if (!activityAlive(activity)) return
        card.removeAllViews()
        card.addView(
            ui.label(
                if (result.ok) result.label else target.label,
                14f,
                if (result.ok) ui.success else ui.error,
                bold = true,
            ),
        )
        if (result.ok && result.label != target.label) {
            card.addView(
                ui.label(
                    "Requested: ${target.label}",
                    11f,
                    ui.textSecondary,
                ),
                ui.matchWrap(topDp = 2),
            )
        }
        card.addView(
            ui.label(
                "${result.latencyMs} ms",
                11f,
                ui.textSecondary,
            ),
            ui.matchWrap(topDp = 2),
        )
        card.addView(
            ui.label(
                if (result.ok) result.text else (result.error ?: "Failed."),
                14f,
                ui.textPrimary,
            ).apply { setTextIsSelectable(true) },
            ui.matchWrap(topDp = 6),
        )
    }

    private companion object {
        /** Longest answer shown in a card; the rest is cut + noted. */
        const val MAX_ANSWER_CHARS = 100_000
    }
}

// ----------------------------------------------------------------- notes

/**
 * Notes: owner-scoped CRUD + search + pin + Markdown share.
 * Notes are never injected into any AI prompt.
 */
private class NotesDialog(private val activity: Activity) {

    private val ui = Ui(activity)
    private val owner: String = FeatureStores.ownerSuffix()
    private var store: NotesStore? = null
    private var corrupt = false

    private lateinit var searchInput: EditText
    private lateinit var listRoot: LinearLayout
    private lateinit var statusLabel: TextView

    fun show() {
        val content = ui.contentRoot()
        content.addView(
            ui.label(
                "আপনার নিজের নোট। এগুলো কোনো AI prompt-এ পাঠানো " +
                    "হয় না, আর প্রতিটি অ্যাকাউন্টের নোট আলাদা থাকে।\n\n" +
                    "Sign in না থাকলে নোট এই ফোনে local হিসেবে " +
                    "থাকে। পরে sign in করলে local নোট সেই " +
                    "অ্যাকাউন্টের নোটে নিজে থেকে মিশবে না — " +
                    "দরকার হলে sign out অবস্থায় backup export " +
                    "করে, sign in করে import করুন।",
                13f,
                ui.textSecondary,
            ),
            ui.matchWrap(),
        )
        searchInput = ui.edit("Search notes…")
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(
                s: CharSequence?, start: Int, count: Int, after: Int,
            ) = Unit

            override fun onTextChanged(
                s: CharSequence?, start: Int, before: Int, count: Int,
            ) = Unit

            override fun afterTextChanged(s: Editable?) {
                renderList()
            }
        })
        content.addView(searchInput, ui.matchWrap(topDp = 10))

        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        actions.addView(
            ui.button("New note") { openEditor(null) },
            LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
            ),
        )
        actions.addView(
            ui.button("Share all") { shareAll() },
            LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
            ).apply { setMargins(ui.dp(8), 0, 0, 0) },
        )
        content.addView(actions, ui.matchWrap(topDp = 8))

        statusLabel = ui.label("", 13f, ui.textSecondary)
        content.addView(statusLabel, ui.matchWrap(topDp = 6))

        listRoot = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(listRoot, ui.matchWrap())

        val dialog = AlertDialog.Builder(activity)
            .setTitle("Notes")
            .setView(ui.rootScroll(content))
            .setNegativeButton("Close", null)
            .show()
        FeaturesUi.track(dialog)
        reload()
    }

    private fun reload() {
        val loaded = FeatureStores.loadNotes(activity, owner)
        corrupt = loaded == null
        store = loaded
        renderList()
    }

    private fun renderList() {
        if (!::listRoot.isInitialized) return
        listRoot.removeAllViews()
        if (corrupt) {
            statusLabel.text =
                "Saved notes data could not be read, so nothing " +
                    "was overwritten. You can start fresh below " +
                    "(the unreadable data is deleted), or close " +
                    "and keep it for recovery."
            listRoot.addView(
                ui.button("Start fresh (delete unreadable data)") {
                    ui.confirmDialog(
                        title = "Start fresh?",
                        message = "The unreadable notes data for " +
                            "this account will be deleted. This " +
                            "cannot be undone.",
                        confirmText = "Delete and start fresh",
                    ) {
                        if (FeatureStores.resetNotes(activity, owner)) {
                            reload()
                        } else {
                            toast(activity, "Could not reset notes.")
                        }
                    }
                },
                ui.matchWrap(topDp = 8),
            )
            return
        }
        val current = store ?: NotesStore()
        val query = searchInput.text.toString()
        val notes = current.search(query)
        statusLabel.text = when {
            current.size == 0 -> "No notes yet. Tap New note."
            notes.isEmpty() -> "No notes match your search."
            else -> "${notes.size} of ${current.size} note(s)"
        }
        for (note in notes) {
            val card = ui.card()
            card.isClickable = true
            card.isFocusable = true
            card.contentDescription =
                "Open note ${note.title.ifBlank { "untitled" }}"
            card.setOnClickListener { openEditor(note) }
            card.addView(
                ui.label(
                    (if (note.pinned) "📌 " else "") +
                        note.title.ifBlank { "(No title)" },
                    15f,
                    ui.textPrimary,
                    bold = true,
                ),
            )
            if (note.body.isNotBlank()) {
                card.addView(
                    ui.label(
                        note.body.trim().take(240),
                        13f,
                        ui.textSecondary,
                    ).apply { maxLines = 3 },
                    ui.matchWrap(topDp = 3),
                )
            }
            if (note.tags.isNotEmpty()) {
                card.addView(
                    ui.label(
                        note.tags.joinToString(" ") { "#$it" },
                        12f,
                        ui.primary,
                    ),
                    ui.matchWrap(topDp = 3),
                )
            }
            card.addView(
                ui.button(if (note.pinned) "Unpin" else "Pin") {
                    mutate { it.togglePin(note.id, System.currentTimeMillis()) }
                },
                ui.matchWrap(topDp = 6),
            )
            listRoot.addView(card)
        }
    }

    /** Run one store mutation + persist; honest failure handling. */
    private fun mutate(block: (NotesStore) -> Any?): Boolean {
        if (FeatureStores.ownerSuffix() != owner) {
            toast(
                activity,
                "The account changed — reopen Notes to continue.",
            )
            return false
        }
        val current = store ?: run {
            toast(activity, "Notes data is unreadable; nothing changed.")
            return false
        }
        block(current)
        if (!FeatureStores.saveNotes(activity, owner, current)) {
            toast(activity, "Note could not be saved.")
            reload()
            return false
        }
        renderList()
        return true
    }

    private fun openEditor(existing: Note?) {
        if (corrupt) {
            toast(activity, "Notes data is unreadable; nothing changed.")
            return
        }
        val content = ui.contentRoot()
        val titleInput = ui.edit("Title").apply {
            setText(existing?.title.orEmpty())
        }
        val bodyInput = ui.edit(
            "Write your note…",
            singleLine = false,
            minLines = 6,
        ).apply { setText(existing?.body.orEmpty()) }
        val tagsInput = ui.edit("Tags, separated by commas").apply {
            setText(existing?.tags?.joinToString(", ").orEmpty())
        }
        val pinnedBox = CheckBox(activity).apply {
            text = "Pinned"
            textSize = 14f
            setTextColor(ui.textPrimary)
            minHeight = ui.dp(48)
            isChecked = existing?.pinned ?: false
        }
        content.addView(titleInput, ui.matchWrap())
        content.addView(bodyInput, ui.matchWrap(topDp = 8))
        content.addView(tagsInput, ui.matchWrap(topDp = 8))
        content.addView(pinnedBox, ui.matchWrap(topDp = 4))
        if (existing != null) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            row.addView(
                ui.button("Share") { shareMarkdown(listOf(existing)) },
                LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                ),
            )
            row.addView(
                ui.button("Delete") {
                    ui.confirmDialog(
                        title = "Delete note?",
                        message = "This note will be deleted. " +
                            "This cannot be undone.",
                        confirmText = "Delete",
                    ) {
                        if (mutate { it.delete(existing.id) }) {
                            editorDialog?.dismiss()
                        }
                    }
                },
                LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                ).apply { setMargins(ui.dp(8), 0, 0, 0) },
            )
            content.addView(row, ui.matchWrap(topDp = 6))
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(if (existing == null) "New note" else "Edit note")
            .setView(ui.rootScroll(content))
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .show()
        editorDialog = dialog
        FeaturesUi.track(dialog) {
            if (editorDialog === dialog) editorDialog = null
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            ?.setOnClickListener {
                val title = titleInput.text.toString()
                val body = bodyInput.text.toString()
                if (title.isBlank() && body.isBlank()) {
                    toast(activity, "Write a title or some text first.")
                    return@setOnClickListener
                }
                val tags = tagsInput.text.toString()
                    .split(",")
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                val now = System.currentTimeMillis()
                val saved = mutate { current ->
                    if (existing == null) {
                        current.create(
                            id = "note-" + UUID.randomUUID().toString(),
                            title = title,
                            body = body,
                            tags = tags,
                            pinned = pinnedBox.isChecked,
                            now = now,
                        )
                    } else {
                        current.update(
                            id = existing.id,
                            title = title,
                            body = body,
                            tags = tags,
                            pinned = pinnedBox.isChecked,
                            now = now,
                        )
                    }
                }
                if (saved) dialog.dismiss()
            }
    }

    private var editorDialog: AlertDialog? = null

    private fun shareAll() {
        val current = store ?: run {
            toast(activity, "Notes data is unreadable.")
            return
        }
        if (current.size == 0) {
            toast(activity, "No notes to share yet.")
            return
        }
        shareMarkdown(current.all())
    }

    private fun shareMarkdown(notes: List<Note>) {
        val current = store ?: NotesStore(notes)
        val markdown = current.exportMarkdown(notes)
        if (markdown.length > MAX_SHARE_CHARS) {
            toast(
                activity,
                "These notes are too large to share at once — " +
                    "share one note at a time.",
            )
            return
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "My notes")
            putExtra(Intent.EXTRA_TEXT, markdown)
        }
        runCatching {
            activity.startActivity(Intent.createChooser(send, "Share notes"))
        }.onFailure { toast(activity, "No app can receive the notes.") }
    }

    private companion object {
        const val MAX_SHARE_CHARS = 200_000
    }
}

// ---------------------------------------------------------------- backup

/**
 * Encrypted backup export/import. Export: passphrase dialog
 * (FLAG_SECURE) -> encrypt off the main thread -> save via
 * ACTION_CREATE_DOCUMENT or publish to Downloads + share
 * (ProjectExport pattern). Import: ACTION_OPEN_DOCUMENT ->
 * passphrase dialog -> decrypt -> preview -> merge-restore of
 * notes/spaces/account-registry only.
 */
private class BackupDialog(
    private val activity: Activity,
    private val launchCreateDocument: (String) -> Unit,
    private val launchOpenDocument: () -> Unit,
) {

    private val ui = Ui(activity)
    private val owner: String = FeatureStores.ownerSuffix()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    fun show() {
        val content = ui.contentRoot()
        content.addView(
            ui.label(
                "Password দিয়ে encrypt করা একটি backup file " +
                    "বানান। File-এ থাকবে: আপনার notes, spaces, " +
                    "settings-এর তথ্য, account-এর তালিকা (শুধু নাম), " +
                    "আর এই অ্যাকাউন্টের chat-এর শিরোনাম।\n\n" +
                    "থাকবে না: কোনো API key, token, cookie বা " +
                    "password, আর project-এর file-ও থাকবে না " +
                    "(project-এর জন্য Project → Export ZIP)।\n\n" +
                    "Restore করলে শুধু notes, spaces আর account-এর " +
                    "তালিকা ফিরে আসবে (আগেরগুলোর সঙ্গে মিশিয়ে)। " +
                    "Chat ফিরিয়ে আনা হবে না, settings-ও বদলানো " +
                    "হবে না — সেগুলো শুধু দেখার জন্য file-এ থাকে।",
                13f,
                ui.textSecondary,
            ),
            ui.matchWrap(),
        )
        content.addView(
            ui.button("Export encrypted backup") { exportFlow() },
            ui.matchWrap(topDp = 14),
        )
        content.addView(
            ui.button("Import backup") {
                runCatching { launchOpenDocument() }
                    .onFailure { toast(activity, "No file picker available.") }
            },
            ui.matchWrap(topDp = 8),
        )
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Encrypted backup")
            .setView(ui.rootScroll(content))
            .setNegativeButton("Close", null)
            .show()
        FeaturesUi.track(dialog) { scope.cancel() }
    }

    // ------------------------------------------------------------ export

    private fun exportFlow() {
        if (FeatureStores.ownerSuffix() != owner) {
            toast(
                activity,
                "The account changed — reopen Backup to export.",
            )
            return
        }
        passphraseDialog(
            title = "Set backup passphrase",
            confirm = true,
        ) { passphrase ->
            val progress = ui.progressDialog("Encrypting backup…")
            val job = scope.launch {
                try {
                    val encrypted = withContext(Dispatchers.IO) {
                        // Owner recheck inside the blocking work too:
                        // buildPayload reads owner-scoped stores, and
                        // the account must not have changed under it.
                        check(FeatureStores.ownerSuffix() == owner) {
                            "The account changed — export again. " +
                                "Nothing was saved."
                        }
                        val payload = buildPayload(activity, owner)
                        EncryptedBackup.encrypt(payload, passphrase)
                    }
                    progress.dismiss()
                    if (!activityAlive(activity)) return@launch
                    if (FeatureStores.ownerSuffix() != owner) {
                        toast(
                            activity,
                            "The account changed — export again. " +
                                "Nothing was saved.",
                        )
                        return@launch
                    }
                    // Same cap the import read enforces, checked
                    // BEFORE any destination is offered: never
                    // write a backup this app cannot read back.
                    // (Encrypted text is ASCII, so chars == bytes.)
                    if (encrypted.length > MAX_BACKUP_BYTES) {
                        val sizeMb =
                            (encrypted.length + 999_999) / 1_000_000
                        ui.messageDialog(
                            "Backup too large",
                            "This backup would be about $sizeMb MB, " +
                                "over the " +
                                "${MAX_BACKUP_BYTES / 1_000_000} MB " +
                                "limit this app can import back, " +
                                "so nothing was saved. Shorten or " +
                                "delete some large notes, then " +
                                "export again.",
                        )
                        return@launch
                    }
                    val fileName = EncryptedBackup.exportFileName()
                    FeaturesUi.setPendingExport(encrypted, fileName)
                    chooseExportDestination(fileName)
                } catch (e: CancellationException) {
                    progress.dismiss()
                    throw e
                } catch (e: Exception) {
                    progress.dismiss()
                    if (activityAlive(activity)) {
                        toast(
                            activity,
                            e.message
                                ?: "Backup could not be created. " +
                                "Nothing was saved.",
                        )
                    }
                }
            }
            // Wipe even if the job is cancelled before it runs.
            job.invokeOnCompletion { passphrase.fill('\u0000') }
        }
    }

    private fun chooseExportDestination(fileName: String) {
        val items = arrayOf(
            "Save file…",
            "Save to Downloads + Share",
        )
        // Item tap dismisses this dialog too, so the dismiss
        // cleanup must know whether the pending text was handed
        // to the SAF picker / Downloads write (which still need
        // it) or the user just backed out (back, outside tap,
        // Cancel) — only the latter clears it here.
        var handedOff = false
        val dialog = AlertDialog.Builder(activity)
            .setTitle(fileName)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> runCatching { launchCreateDocument(fileName) }
                        .onSuccess { handedOff = true }
                        .onFailure {
                            FeaturesUi.setPendingExport(null, null)
                            toast(activity, "No file picker available.")
                        }
                    1 -> {
                        handedOff = true
                        publishToDownloadsAndShare(fileName)
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
        FeaturesUi.track(dialog) {
            if (!handedOff) FeaturesUi.setPendingExport(null, null)
        }
    }

    /**
     * ProjectExport pattern: publish into Downloads/WebsiteBuilder
     * via MediaStore (Android 10+), then share the content URI.
     * Older Android has no permission-free route — say so and
     * point at "Save file…" instead of pretending.
     */
    private fun publishToDownloadsAndShare(fileName: String) {
        val (text, _) = FeaturesUi.pendingExport()
        if (text == null) {
            toast(activity, "Backup is no longer ready — export again.")
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            FeaturesUi.setPendingExport(null, null)
            toast(
                activity,
                "Downloads share needs Android 10 or newer. " +
                    "Use \"Save file…\" instead.",
            )
            return
        }
        val appContext = activity.applicationContext
        scope.launch {
            val uri = try {
                withContext(Dispatchers.IO) {
                    runCatching {
                        publishToDownloads(appContext, fileName, text)
                    }.getOrNull()
                }
            } catch (e: CancellationException) {
                FeaturesUi.setPendingExport(null, null)
                throw e
            }
            FeaturesUi.setPendingExport(null, null)
            if (!activityAlive(activity)) return@launch
            if (uri == null) {
                toast(
                    activity,
                    "Could not save to Downloads. " +
                        "Export again and use \"Save file…\".",
                )
                return@launch
            }
            toast(activity, "Saved to Downloads/WebsiteBuilder.")
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/octet-stream"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, fileName)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                clipData = ClipData.newRawUri("encrypted backup", uri)
            }
            runCatching {
                activity.startActivity(
                    Intent.createChooser(send, "Share encrypted backup"),
                )
            }.onFailure {
                toast(
                    activity,
                    "Saved in Downloads; no app can receive it here.",
                )
            }
        }
    }

    private fun publishToDownloads(
        context: Context,
        fileName: String,
        text: String,
    ): Uri? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                "Download/WebsiteBuilder",
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            values,
        ) ?: return null
        return try {
            val out = resolver.openOutputStream(uri)
                ?: throw IOException("no output stream")
            out.use { stream ->
                stream.write(text.toByteArray(Charsets.UTF_8))
            }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            if (resolver.update(uri, values, null, null) == 0) {
                throw IOException("could not publish backup")
            }
            uri
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    // ------------------------------------------------------------ import

    fun startImport(uri: Uri) {
        val appContext = activity.applicationContext
        scope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching { readCapped(appContext, uri) }.getOrNull()
            }
            if (!activityAlive(activity)) return@launch
            if (text == null) {
                toast(
                    activity,
                    "That file could not be read, or it is too " +
                        "large to be a backup from this app.",
                )
                return@launch
            }
            passphraseDialog(
                title = "Enter backup passphrase",
                confirm = false,
            ) { passphrase ->
                val progress = ui.progressDialog("Decrypting backup…")
                val job = scope.launch {
                    try {
                        // Decrypt + decode the preview counts off
                        // the main thread (notes can be megabytes).
                        val (result, preview) =
                            withContext(Dispatchers.IO) {
                                val decrypted = EncryptedBackup
                                    .decrypt(text, passphrase)
                                val message = (decrypted as?
                                    EncryptedBackup.DecryptResult
                                        .Success)
                                    ?.let { previewMessage(it.payload) }
                                decrypted to message
                            }
                        progress.dismiss()
                        if (!activityAlive(activity)) return@launch
                        when (result) {
                            is EncryptedBackup.DecryptResult.Success ->
                                previewRestore(
                                    result.payload,
                                    preview.orEmpty(),
                                )
                            is EncryptedBackup.DecryptResult.Failure ->
                                ui.messageDialog(
                                "Import failed",
                                when (result.reason) {
                                    EncryptedBackup.FailureReason
                                        .WRONG_PASSPHRASE_OR_TAMPERED ->
                                        "Wrong passphrase, or the " +
                                            "file was changed. " +
                                            "Nothing was restored."
                                    EncryptedBackup.FailureReason
                                        .MALFORMED ->
                                        "This is not a backup file " +
                                            "from this app. Nothing " +
                                            "was restored."
                                    EncryptedBackup.FailureReason
                                        .UNSUPPORTED_VERSION ->
                                        "This backup was made by a " +
                                            "newer version of the " +
                                            "app. Update the app, " +
                                            "then import again."
                                },
                            )
                        }
                    } catch (e: CancellationException) {
                        progress.dismiss()
                        throw e
                    } catch (e: Exception) {
                        progress.dismiss()
                        if (activityAlive(activity)) {
                            ui.messageDialog(
                                "Import failed",
                                "This backup could not be read. " +
                                    "Nothing was restored.",
                            )
                        }
                    }
                }
                // Wipe even if the job is cancelled before it runs.
                job.invokeOnCompletion { passphrase.fill('\u0000') }
            }
        }
    }

    private fun readCapped(context: Context, uri: Uri): String? {
        val input = context.contentResolver.openInputStream(uri)
            ?: return null
        input.use { stream ->
            // Bounded read: a huge picked file must not OOM the
            // import before the size check can run. Chunks are
            // kept exact-size (no doubling buffer), so peak memory
            // stays ~2x the cap plus the decoded string.
            val chunks = mutableListOf<ByteArray>()
            val buffer = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                if (total + read > MAX_BACKUP_BYTES) return null
                chunks.add(buffer.copyOf(read))
                total += read
            }
            val bytes = ByteArray(total)
            var offset = 0
            for (chunk in chunks) {
                chunk.copyInto(bytes, offset)
                offset += chunk.size
            }
            return String(bytes, Charsets.UTF_8)
        }
    }

    /**
     * Preview text with counts decoded from the actual section
     * data — never the payload's own "count" entries, which a
     * tampered/hand-made backup could lie about. Absent section,
     * present-but-unreadable section, and present-with-N-items
     * are three different lines. Blocking decode: call off main.
     */
    private fun previewMessage(
        payload: EncryptedBackup.BackupPayload,
    ): String {
        val sections = payload.sections
        fun line(label: String, raw: String?, count: Int?): String =
            when {
                raw == null -> "• $label: not in this backup"
                count == null ->
                    "• $label: in this backup but unreadable — " +
                        "will NOT be restored"
                else -> "• $label: $count"
            }
        val notesRaw = sections["notes"]?.get("notesJson")
        val notesCount = notesRaw?.takeIf { it.isNotBlank() }
            ?.let { NotesStore.deserializeStrict(it)?.size }
        val spacesRaw = sections["spaces"]?.get("spacesJson")
        val spacesCount = spacesRaw?.takeIf { it.isNotBlank() }
            ?.let { decodeSpacesStrict(it)?.size }
        val registryRaw = sections["accounts"]?.get("registry")
        val registryCount = registryRaw?.takeIf { it.isNotBlank() }
            ?.let { MultiAccountCodec.decode(it)?.size }
        val titlesSection = sections["chatTitles"]
        val titleCount = titlesSection?.keys?.count { key ->
            key.startsWith("title") &&
                key.removePrefix("title")
                    .let { suffix ->
                        suffix.isNotEmpty() &&
                            suffix.all { ch -> ch.isDigit() }
                    }
        }
        val settingsLine = if (sections["settings"] != null) {
            "• Settings info (reference only): yes"
        } else {
            "• Settings info (reference only): not in this backup"
        }
        return "This backup contains:\n" +
            line("Notes", notesRaw, notesCount) + "\n" +
            line("Spaces", spacesRaw, spacesCount) + "\n" +
            line("Account list", registryRaw, registryCount) + "\n" +
            line(
                "Chat titles (reference only)",
                titlesSection?.let { "present" },
                titleCount,
            ) + "\n" +
            settingsLine + "\n\n" +
            "Restore merges notes, spaces and the account list " +
            "into what is already here — existing items are kept. " +
            "Chats are NOT restored and settings are NOT changed."
    }

    private fun previewRestore(
        payload: EncryptedBackup.BackupPayload,
        message: String,
    ) {
        if (FeatureStores.ownerSuffix() != owner) {
            toast(
                activity,
                "The account changed — import the backup again.",
            )
            return
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Restore backup?")
            .setMessage(message)
            .setPositiveButton("Restore") { _, _ -> restore(payload) }
            .setNegativeButton("Cancel", null)
            .show()
        FeaturesUi.track(dialog)
    }

    private fun restore(payload: EncryptedBackup.BackupPayload) {
        if (FeatureStores.ownerSuffix() != owner) {
            toast(
                activity,
                "The account changed — import the backup again.",
            )
            return
        }
        val progress = ui.progressDialog("Restoring…")
        scope.launch {
            try {
                val report = withContext(Dispatchers.IO) {
                    restorePayload(activity, owner, payload)
                }
                progress.dismiss()
                if (!activityAlive(activity)) return@launch
                ui.messageDialog("Restore finished", report)
            } catch (e: CancellationException) {
                progress.dismiss()
                throw e
            } catch (e: Exception) {
                progress.dismiss()
                if (activityAlive(activity)) {
                    ui.messageDialog(
                        "Restore stopped",
                        "Restore hit an error partway. Some items " +
                            "may already have been merged — check " +
                            "Notes/Spaces/Accounts before retrying.",
                    )
                }
            }
        }
    }

    // --------------------------------------------------------- passphrase

    /**
     * Passphrase entry, FLAG_SECURE. The CharArray handed to
     * [onPassphrase] is owned by the caller, which wipes it after
     * encrypt/decrypt; the fields are cleared here either way.
     */
    private fun passphraseDialog(
        title: String,
        confirm: Boolean,
        onPassphrase: (CharArray) -> Unit,
    ) {
        val content = ui.contentRoot()
        content.addView(
            ui.label(
                "এই passphrase ভুলে গেলে backup আর খোলা যাবে না — " +
                    "কোথাও নিরাপদে লিখে রাখুন। কমপক্ষে " +
                    "$MIN_PASSPHRASE_CHARS অক্ষর দিন।",
                13f,
                ui.textSecondary,
            ),
            ui.matchWrap(),
        )
        val first = ui.edit("Passphrase", password = true)
        content.addView(first, ui.matchWrap(topDp = 10))
        val second = if (confirm) {
            ui.edit("Passphrase again", password = true).also {
                content.addView(it, ui.matchWrap(topDp = 8))
            }
        } else {
            null
        }
        // FLAG_SECURE must be set before show(), or a recents
        // thumbnail/screenshot can capture the passphrase window.
        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(ui.rootScroll(content))
            .setPositiveButton("Continue", null)
            .setNegativeButton("Cancel", null)
            .create()
            .secureWindow()
        dialog.show()
        FeaturesUi.track(dialog) {
            first.text.clear()
            second?.text?.clear()
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            ?.setOnClickListener {
                val value = first.text.toString()
                if (value.length < MIN_PASSPHRASE_CHARS) {
                    toast(
                        activity,
                        "Passphrase must be at least " +
                            "$MIN_PASSPHRASE_CHARS characters.",
                    )
                    return@setOnClickListener
                }
                if (second != null &&
                    second.text.toString() != value
                ) {
                    toast(activity, "Passphrases do not match.")
                    return@setOnClickListener
                }
                val chars = value.toCharArray()
                first.text.clear()
                second?.text?.clear()
                dialog.dismiss()
                onPassphrase(chars)
            }
    }

    private companion object {
        const val MIN_PASSPHRASE_CHARS = 8

        /**
         * One cap both ways: export refuses to write an encrypted
         * backup longer than this, import refuses to read a file
         * larger than this — so every backup this app writes is
         * one it can read back. 16 MB covers a full notes store
         * (500 x 20k chars, mostly-ASCII) after Base64, stays well
         * under EncryptedBackup.MAX_ENCODED_CHARS (32M, so decrypt
         * accepts anything import read), and the chunked read
         * keeps peak memory ~2x the cap on a 4 GB phone.
         */
        const val MAX_BACKUP_BYTES = 16_000_000
        const val MAX_TITLES = 200
    }

    // ------------------------------------------------------ payload build

    /**
     * Backup contents (blocking reads — call off the main
     * thread). Deliberately absent: API keys, tokens, cookies,
     * passwords, project files, chat bodies. [EncryptedBackup]
     * additionally strips any secret-named section/entry and any
     * entry whose VALUE looks secret-shaped — which, for the
     * whole-blob entries here (notesJson/spacesJson/registry),
     * would silently drop the entire section if e.g. one note
     * contains an API-key-shaped string. So the payload is
     * pre-sanitized here and the export ABORTS, naming the
     * section, if anything would be stripped; counts are also
     * verified against the decoded blobs before returning.
     * Section/entry names avoid secret-shaped words so the
     * sanitizer keeps them (e.g. "chatTitles", not "sessions").
     */
    private fun buildPayload(
        context: Context,
        owner: String,
    ): EncryptedBackup.BackupPayload {
        val notes = FeatureStores.loadNotes(context, owner)
            ?: throw IllegalStateException(
                "Saved notes data is unreadable, so the backup " +
                    "would silently miss your notes. Open Notes " +
                    "first, then export again. Nothing was saved.",
            )
        val spacesRaw = context.applicationContext
            .getSharedPreferences(
                FeatureStores.SPACES_PREFS,
                Context.MODE_PRIVATE,
            )
            .getString(FeatureStores.KEY_SPACES + "_" + owner, null)
        if (decodeSpacesStrict(spacesRaw) == null) {
            throw IllegalStateException(
                "Saved spaces data is unreadable, so the backup " +
                    "would silently miss your spaces. Nothing " +
                    "was saved.",
            )
        }
        val spaces = SpaceStore(context).listSpaces()
        val prefs = Prefs.get(context)
        val registry = FeatureStores.loadRegistry(context)
            ?: throw IllegalStateException(
                "Saved account list is unreadable, so the backup " +
                    "would silently miss it. Open Accounts " +
                    "first, then export again. Nothing was saved.",
            )
        val titles = runCatching {
            SessionStore(context)
                .listSessionsForOwner(ChatSync.currentOwnerHashOrNull())
                .map { it.title.trim() }
                .filter { it.isNotEmpty() }
                .take(MAX_TITLES)
        }.getOrDefault(emptyList())
        val titleEntries = LinkedHashMap<String, String>()
        titleEntries["count"] = titles.size.toString()
        titles.forEachIndexed { index, title ->
            titleEntries["title$index"] = title.take(200)
        }
        val notesJson = notes.serialize()
        val spacesJson = encodeSpaces(spaces)
        val registryText = MultiAccountCodec.encode(registry)
        // Counts must match the blobs they describe: verify by
        // decoding each blob back before it goes in the payload.
        check(
            NotesStore.deserializeStrict(notesJson)?.size ==
                notes.size,
        ) {
            "Backup stopped: the notes section did not round-trip, " +
                "so its count would not match its contents. " +
                "Nothing was saved."
        }
        check(decodeSpacesStrict(spacesJson)?.size == spaces.size) {
            "Backup stopped: the spaces section did not " +
                "round-trip, so its count would not match its " +
                "contents. Nothing was saved."
        }
        check(
            MultiAccountCodec.decode(registryText)?.size ==
                registry.size,
        ) {
            "Backup stopped: the accounts section did not " +
                "round-trip. Nothing was saved."
        }
        check(titleEntries.size - 1 == titles.size) {
            "Backup stopped: the chatTitles count would not match " +
                "its contents. Nothing was saved."
        }
        val payload = EncryptedBackup.BackupPayload(
            mapOf(
                "meta" to mapOf(
                    "app" to "Website Builder",
                    "format" to "1",
                    "exportedAtMs" to
                        System.currentTimeMillis().toString(),
                ),
                "notes" to mapOf(
                    "count" to notes.size.toString(),
                    "notesJson" to notesJson,
                ),
                "spaces" to mapOf(
                    "count" to spaces.size.toString(),
                    "spacesJson" to spacesJson,
                ),
                "settings" to mapOf(
                    "agentMode" to prefs.agentMode.name,
                    "freeLanesEnabled" to
                        prefs.freeLanesEnabled.toString(),
                    "pinnedModelProvider" to prefs.pinnedModelProvider,
                    "pinnedModelId" to prefs.pinnedModelId,
                    "assistantName" to prefs.assistantName,
                ),
                "accounts" to mapOf(
                    "registry" to registryText,
                ),
                "chatTitles" to titleEntries,
            ),
        )
        // Pre-sanitize: encrypt() sanitizes again, but silently.
        // If anything here would be stripped, abort naming the
        // section/entry instead of writing a backup that is
        // quietly missing the user's notes/spaces/account list.
        val sanitized = EncryptedBackup.sanitize(payload)
        val stripped = mutableListOf<String>()
        for ((section, entries) in payload.sections) {
            val kept = sanitized.sections[section]
            if (kept == null) {
                stripped += section
            } else {
                val lost = entries.keys.filter { key ->
                    kept[key] != entries[key]
                }
                if (lost.isNotEmpty()) {
                    stripped += "$section (${lost.joinToString()})"
                }
            }
        }
        if (stripped.isNotEmpty()) {
            throw IllegalStateException(
                "Backup stopped: the " +
                    stripped.joinToString() +
                    " section contains text that looks like a " +
                    "secret (for example an API key, or a line " +
                    "like \"token: ...\"), so it would have been " +
                    "left out of the backup. Remove or reword " +
                    "that text (or change that setting), then " +
                    "export again. Nothing was saved.",
            )
        }
        return sanitized
    }

    /**
     * Merge-restore notes + spaces + account registry only.
     * Existing items win on id/name clashes; nothing existing is
     * deleted or overwritten. Chats and settings are never
     * touched. Returns a plain report for the user.
     */
    private fun restorePayload(
        context: Context,
        owner: String,
        payload: EncryptedBackup.BackupPayload,
    ): String {
        if (FeatureStores.ownerSuffix() != owner) {
            return "The account changed — nothing was restored. " +
                "Import the backup again."
        }
        val lines = mutableListOf<String>()

        // Notes (owner-scoped). Absent, present-but-unreadable,
        // and present-and-decoded are reported differently.
        val notesRaw = payload.sections["notes"]?.get("notesJson")
        val importedNotes = notesRaw?.takeIf { it.isNotBlank() }
            ?.let { NotesStore.deserializeStrict(it) }
        val existingNotes = FeatureStores.loadNotes(context, owner)
        when {
            notesRaw == null ->
                lines += "Notes: none in this backup."
            importedNotes == null ->
                lines += "Notes: NOT restored — the notes data " +
                    "in this backup is unreadable."
            existingNotes == null ->
                lines += "Notes: NOT restored — saved notes data " +
                    "on this phone is unreadable and was left " +
                    "untouched."
            else -> {
                var added = 0
                var skipped = 0
                for (note in importedNotes.all()) {
                    if (existingNotes.add(note)) added++ else skipped++
                }
                val saved = added == 0 ||
                    FeatureStores.saveNotes(context, owner, existingNotes)
                lines += if (saved) {
                    "Notes: $added added, $skipped already here."
                } else {
                    "Notes: could not be saved."
                }
            }
        }

        // Spaces (owner-scoped, same stored value SpaceStore uses).
        val spacesRaw = payload.sections["spaces"]?.get("spacesJson")
        val importedSpaces = spacesRaw?.takeIf { it.isNotBlank() }
            ?.let { decodeSpacesStrict(it) }
        if (spacesRaw == null || importedSpaces?.isEmpty() == true) {
            lines += "Spaces: none in this backup."
        } else if (importedSpaces == null) {
            lines += "Spaces: NOT restored — the spaces data " +
                "in this backup is unreadable."
        } else {
            val prefs = context.applicationContext.getSharedPreferences(
                FeatureStores.SPACES_PREFS,
                Context.MODE_PRIVATE,
            )
            val key = FeatureStores.KEY_SPACES + "_" + owner
            val existing = decodeSpacesStrict(prefs.getString(key, null))
            if (existing == null) {
                lines += "Spaces: NOT restored — saved spaces " +
                    "data on this phone is unreadable and was " +
                    "left untouched."
            } else {
                val merged = existing.toMutableList()
                var added = 0
                var skipped = 0
                for (space in importedSpaces) {
                    val clash = merged.any {
                        it.id == space.id ||
                            it.name.equals(space.name, ignoreCase = true)
                    }
                    if (clash || merged.size >= SpaceStore.MAX_SPACES) {
                        skipped++
                    } else {
                        merged.add(space)
                        added++
                    }
                }
                val saved = added == 0 || prefs.edit()
                    .putString(key, encodeSpaces(merged))
                    .commit()
                lines += if (saved) {
                    "Spaces: $added added, $skipped already here."
                } else {
                    "Spaces: could not be saved."
                }
            }
        }

        // Account registry (metadata only; existing rows win,
        // current active row is kept unless there is none).
        val registryRaw = payload.sections["accounts"]
            ?.get("registry")
        val importedRegistry = registryRaw
            ?.takeIf { it.isNotBlank() }
            ?.let { MultiAccountCodec.decode(it) }
        val existingRegistry = FeatureStores.loadRegistry(context)
        when {
            registryRaw == null ->
                lines += "Account list: none in this backup."
            importedRegistry == null ->
                lines += "Account list: NOT restored — the " +
                    "account data in this backup is unreadable."
            existingRegistry == null ->
                lines += "Account list: NOT restored — saved " +
                    "account data on this phone is unreadable " +
                    "and was left untouched."
            else -> {
                var added = 0
                var skipped = 0
                for (session in importedRegistry.listSorted()) {
                    when (existingRegistry.add(session)) {
                        AddSessionResult.ADDED -> added++
                        else -> skipped++
                    }
                }
                if (existingRegistry.activeId == null) {
                    importedRegistry.activeId?.let { activeId ->
                        if (existingRegistry.contains(activeId)) {
                            existingRegistry.switchManually(
                                activeId,
                                System.currentTimeMillis(),
                            )
                        }
                    }
                }
                val saved = FeatureStores.saveRegistry(
                    context,
                    existingRegistry,
                )
                lines += if (saved) {
                    "Account list: $added added, $skipped already here."
                } else {
                    "Account list: could not be saved."
                }
            }
        }

        lines += "Chats were not restored and settings were " +
            "not changed (reference only in the backup)."
        return lines.joinToString("\n")
    }
}

// -------------------------------------------------------------- accounts

/**
 * Accounts: provider-wise multi-account sessions with isolated WebView
 * profiles (Muse, ChatGPT, Claude, Gemini, DeepSeek, Grok, Perplexity, plus
 * custom services) and one-tap manual switching.
 *
 * Hard guarantees preserved:
 * - Zero credentials/cookies/tokens are stored inside [AccountSession].
 * - Zero automatic quota rotation or proxy routing: switching is always an
 *   explicit tap, and a limited active account falls back only to the user's
 *   own API key, then free lane, then stop-and-ask ([decideRoute]).
 */
private class AccountsDialog(
    private val activity: Activity,
    private val onSignOut: () -> Unit,
    private val onSignIn: () -> Unit,
    private val onOpenSession: ((AccountSession) -> Unit)?,
    private val onDeleteSessionProfile: ((AccountSession) -> Unit)?,
    private val activeBrowserSessionId: String?,
) {

    private val ui = Ui(activity)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val multiProfileSupported = WebViewProfiles.isMultiProfileSupported()
    private var registry: MultiAccountRegistry? = null
    private var corrupt = false
    private var apiKeyAvailable: Boolean? = null
    private var activeFilter: String = "All"
    private var profileSizesBytes: Map<String, Long> = emptyMap()
    private var orphanProfiles: List<String> = emptyList()

    private lateinit var currentLabel: TextView
    private lateinit var routeLabel: TextView
    private lateinit var filterRow: LinearLayout
    private lateinit var listRoot: LinearLayout
    private var dialog: AlertDialog? = null

    fun show() {
        val content = ui.contentRoot()
        content.setBackgroundColor(ui.color(R.color.background))

        // Inner status card (#1D242E + #252C36 border) with ∞ Unlimited emerald badge.
        val statusCard = ui.innerCard(topDp = 0)
        val badgeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        badgeRow.addView(
            ui.badgeUnlimited("∞ Unlimited").apply {
                contentDescription = "Unlimited isolated sessions badge"
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = ui.dp(8) },
        )
        val isolationStatus = if (multiProfileSupported) {
            "Isolated profiles: ON"
        } else {
            "Shared fallback mode"
        }
        badgeRow.addView(
            ui.label(
                isolationStatus,
                12f,
                if (multiProfileSupported) ui.success else ui.warning,
                bold = true,
            ),
        )
        statusCard.addView(badgeRow, ui.matchWrap())
        statusCard.addView(
            ui.label(
                "প্রতিটি provider account আলাদা WebView profile-এ logged-in " +
                    "থাকে — এক tap-এ switch করা যাবে। এখানে কোনো password বা " +
                    "token রাখা হয় না। অ্যাপ নিজে থেকে কখনো quota ঘোরায় না।",
                12f,
                ui.textSecondary,
            ),
            ui.matchWrap(topDp = 6),
        )
        currentLabel = ui.label("", 13f, ui.textPrimary, bold = true)
        statusCard.addView(currentLabel, ui.matchWrap(topDp = 8))
        routeLabel = ui.label("", 12f, ui.textSecondary)
        statusCard.addView(routeLabel, ui.matchWrap(topDp = 3))
        content.addView(statusCard)

        // Primary CTA pill row (+ Add Account) + transparent text link (+ Custom Site).
        val ctaRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        ctaRow.addView(
            ui.pillPrimaryButton("+ Add Account") {
                addDialog(MultiAccountPresets.all.firstOrNull())
            }.apply {
                contentDescription = "Add Account"
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = ui.dp(8) },
        )
        ctaRow.addView(
            ui.textLinkButton("+ Custom Site") { addDialog(null) }.apply {
                contentDescription = "Add custom site account"
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        content.addView(ctaRow, ui.matchWrap(topDp = 12))

        // Filter pills row (All N, Work N, Personal N, Research N, provider counts).
        filterRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        content.addView(
            HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                addView(filterRow)
            },
            ui.matchWrap(topDp = 8),
        )

        // Quick-add provider preset pills header + Manage all → link.
        val presetHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        presetHeader.addView(
            ui.label(
                "Add AI Preset",
                13f,
                ui.textPrimary,
                bold = true,
            ),
            LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f,
            ),
        )
        presetHeader.addView(
            ui.textLinkButton("Manage all →") {
                activeFilter = "All"
                render()
            }.apply {
                contentDescription = "Show all accounts"
            },
        )
        content.addView(presetHeader, ui.matchWrap(topDp = 10))

        val presetRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        for (preset in MultiAccountPresets.all) {
            presetRow.addView(
                ui.pillSecondaryButton("+ ${preset.displayName}") { addDialog(preset) }.apply {
                    contentDescription = "Add ${preset.displayName} account"
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { setMargins(0, 0, ui.dp(6), 0) },
            )
        }
        content.addView(
            HorizontalScrollView(activity).apply {
                isHorizontalScrollBarEnabled = false
                addView(presetRow)
            },
            ui.matchWrap(topDp = 4),
        )

        listRoot = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(listRoot, ui.matchWrap(topDp = 6))

        val shown = AlertDialog.Builder(activity)
            .setTitle("Accounts & Profiles")
            .setView(ui.rootScroll(content))
            .setNegativeButton("Close", null)
            .show()
        dialog = shown
        FeaturesUi.track(shown) { scope.cancel() }

        reload()
        recordCurrentAccount()
        render()
        refreshStorageStats()
        // API-key availability decrypts key metadata: off main.
        scope.launch {
            val available = withContext(Dispatchers.IO) {
                runCatching {
                    KeyStore(activity.applicationContext).count() > 0
                }.getOrDefault(false)
            }
            apiKeyAvailable = available
            if (activityAlive(activity)) renderRoute()
        }
    }

    private fun refreshStorageStats() {
        val current = registry ?: return
        val providerSessions = current.listSorted().filterNot {
            MultiAccountPresets.isAppGoogleSession(it)
        }
        val knownNames = providerSessions
            .map { MultiAccountPresets.profileNameFor(it) }
            .toSet()
        // ProfileStore API must be queried on Main thread.
        orphanProfiles = if (multiProfileSupported) {
            runCatching { WebViewProfiles.findOrphanProfiles(knownNames) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val appCtx = activity.applicationContext
        scope.launch {
            val sizes = withContext(Dispatchers.IO) {
                buildMap<String, Long> {
                    for (session in providerSessions) {
                        val name = MultiAccountPresets.profileNameFor(session)
                        put(session.id, WebViewProfiles.estimateProfileBytes(appCtx, name))
                    }
                }
            }
            profileSizesBytes = sizes
            if (activityAlive(activity)) render()
        }
    }

    private fun reload() {
        val loaded = FeatureStores.loadRegistry(activity)
        corrupt = loaded == null
        registry = loaded
    }

    private fun currentUser() = runCatching {
        WorkingPanel.auth(activity).currentUser()
    }.getOrNull()

    private fun currentOwnerHash(): String? =
        ChatSync.currentOwnerHashOrNull()?.takeIf { it.isNotBlank() }

    /** Masked label for the signed-in Google app account, or null signed out. */
    private fun currentMaskedLabel(): String? {
        val user = currentUser() ?: return null
        val email = user.email?.trim().orEmpty()
        if (email.contains("@")) return maskEmail(email)
        return user.displayName?.trim()
            ?.take(MultiAccountValidation.MAX_LABEL_LENGTH)
            ?.takeIf { it.isNotEmpty() }
            ?: "Signed-in account"
    }

    /**
     * Records the app's currently signed-in Firebase/Google account using a
     * stable owner hash binding (never masked email matching), so renames
     * do not create duplicates and similar emails do not collide.
     *
     * Never steals [MultiAccountRegistry.activeId] away from an active
     * provider browser session.
     */
    private fun recordCurrentAccount() {
        val current = registry ?: return
        val label = currentMaskedLabel() ?: return
        val ownerHash = currentOwnerHash() ?: return
        val now = System.currentTimeMillis()
        val mappedId = FeatureStores.googleSessionIdForOwner(activity, ownerHash)
        val existingByOwner = mappedId?.let { current.get(it) }
            ?.takeIf { MultiAccountPresets.isAppGoogleSession(it) }

        var changed = false
        if (existingByOwner != null) {
            if (current.activeId == null) {
                current.switchManually(existingByOwner.id, now)
                changed = true
            }
        } else if (current.size < MultiAccountRegistry.MAX_ACCOUNTS) {
            val id = "acct-" + UUID.randomUUID().toString().take(12)
            val result = current.createAndAdd(
                id = id,
                label = label,
                provider = MultiAccountPresets.APP_GOOGLE_PROVIDER,
                purpose = MultiAccountPresets.APP_GOOGLE_PURPOSE,
                now = now,
            )
            if (result == AddSessionResult.ADDED) {
                FeatureStores.bindGoogleOwnerToSession(activity, ownerHash, id)
                if (current.activeId == null) {
                    current.switchManually(id, now)
                }
                changed = true
            }
        }
        if (changed) FeatureStores.saveRegistry(activity, current)
    }

    private fun render() {
        if (!::listRoot.isInitialized) return
        val label = currentMaskedLabel()
        currentLabel.text = if (label != null) {
            "App Google sign-in: $label"
        } else {
            "App Google sign-in: Not signed in"
        }
        renderRoute()
        listRoot.removeAllViews()
        if (corrupt) {
            listRoot.addView(
                ui.label(
                    "Saved account list could not be read, so nothing was " +
                        "overwritten. You can start fresh below (the " +
                        "unreadable data is deleted), or close and keep it.",
                    13f,
                    ui.error,
                ),
                ui.matchWrap(topDp = 10),
            )
            listRoot.addView(
                ui.button("Start fresh (delete unreadable data)") {
                    ui.confirmDialog(
                        title = "Start fresh?",
                        message = "The unreadable account list will be " +
                            "deleted. This cannot be undone. No account " +
                            "is signed out.",
                        confirmText = "Delete and start fresh",
                    ) {
                        if (FeatureStores.resetRegistry(activity)) {
                            reload()
                            recordCurrentAccount()
                            render()
                        } else {
                            toast(activity, "Could not reset the list.")
                        }
                    }
                },
                ui.matchWrap(topDp = 8),
            )
            return
        }
        val current = registry ?: MultiAccountRegistry()
        val ordered = MultiAccountPresets.sortForDisplay(current.listSorted())
        val allProviderSessions = ordered.filterNot {
            MultiAccountPresets.isAppGoogleSession(it)
        }
        val googleSessions = ordered.filter {
            MultiAccountPresets.isAppGoogleSession(it)
        }
        val now = System.currentTimeMillis()

        // Render interactive filter pills (All, Work, Personal, Research, providers).
        if (::filterRow.isInitialized) {
            filterRow.removeAllViews()
            val workCount = allProviderSessions.count {
                it.purpose.contains("work", ignoreCase = true) ||
                    it.label.contains("work", ignoreCase = true)
            }
            val personalCount = allProviderSessions.count {
                it.purpose.contains("personal", ignoreCase = true) ||
                    it.label.contains("personal", ignoreCase = true)
            }
            val researchCount = allProviderSessions.count {
                it.purpose.contains("research", ignoreCase = true) ||
                    it.label.contains("research", ignoreCase = true)
            }
            val filters = mutableListOf(
                "All" to allProviderSessions.size,
                "Work" to workCount,
                "Personal" to personalCount,
                "Research" to researchCount,
            )
            for (preset in MultiAccountPresets.all) {
                val pCount = allProviderSessions.count {
                    it.provider.equals(preset.displayName, ignoreCase = true)
                }
                if (pCount > 0) {
                    filters.add(preset.displayName to pCount)
                }
            }
            for ((name, count) in filters) {
                val selected = activeFilter.equals(name, ignoreCase = true)
                val chip = if (selected) {
                    ui.pillPrimaryButton("$name $count") {
                        activeFilter = name
                        render()
                    }
                } else {
                    ui.pillSecondaryButton(name, count) {
                        activeFilter = name
                        render()
                    }
                }
                chip.contentDescription = "Filter $name accounts ($count)"
                filterRow.addView(
                    chip,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { rightMargin = ui.dp(6) },
                )
            }
        }

        val providerSessions = when (activeFilter) {
            "All" -> allProviderSessions
            "Work", "Personal", "Research" -> allProviderSessions.filter {
                it.purpose.contains(activeFilter, ignoreCase = true) ||
                    it.label.contains(activeFilter, ignoreCase = true)
            }
            else -> allProviderSessions.filter {
                it.provider.equals(activeFilter, ignoreCase = true)
            }
        }

        if (orphanProfiles.isNotEmpty()) {
            val orphans = orphanProfiles.toList()
            listRoot.addView(
                ui.pillSecondaryButton("Clean unused profiles (${orphans.size})") {
                    ui.confirmDialog(
                        title = "Clean unused profiles?",
                        message = "Delete ${orphans.size} leftover WebView profile folder(s) " +
                            "that are no longer linked to any saved account?",
                        confirmText = "Clean",
                    ) {
                        var removed = 0
                        for (name in orphans) {
                            if (WebViewProfiles.deleteProfile(name)) removed++
                        }
                        toast(activity, "Cleaned $removed unused profile(s).")
                        refreshStorageStats()
                    }
                },
                ui.matchWrap(topDp = 8),
            )
        }
        listRoot.addView(
            ui.label(
                "AI Provider Profiles (${providerSessions.size})",
                13f,
                ui.primary,
                bold = true,
            ),
            ui.matchWrap(topDp = 10),
        )
        if (providerSessions.isEmpty()) {
            listRoot.addView(
                ui.label(
                    if (activeFilter == "All") {
                        "উপরের Muse, ChatGPT, Claude, Gemini, DeepSeek, Grok " +
                            "বা Perplexity preset-এ tap করে account যোগ করুন।"
                    } else {
                        "\"$activeFilter\" ফিল্টারে কোনো account নেই।"
                    },
                    13f,
                    ui.textSecondary,
                ),
                ui.matchWrap(topDp = 4),
            )
        } else {
            for (session in providerSessions) {
                listRoot.addView(sessionCard(session, now, isAppGoogle = false))
            }
        }

        if (googleSessions.isNotEmpty() || currentUser() != null) {
            listRoot.addView(
                ui.label(
                    "App Google Account",
                    13f,
                    ui.primary,
                    bold = true,
                ),
                ui.matchWrap(topDp = 14),
            )
            for (session in googleSessions) {
                listRoot.addView(sessionCard(session, now, isAppGoogle = true))
            }
        }
    }

    private fun renderRoute() {
        if (!::routeLabel.isInitialized) return
        val current = registry
        if (current == null) {
            routeLabel.text = ""
            return
        }
        val available = apiKeyAvailable
        routeLabel.text = if (available == null) {
            "Checking your API keys…"
        } else {
            val decision = decideRoute(
                activeSession = current.active(),
                apiKeyAvailable = available,
                // Keyless free lanes always exist in this app;
                // they can still fail, which the chat shows.
                freeLaneAvailable = true,
                now = System.currentTimeMillis(),
            )
            "Fallback route: ${decision.route.name}\n" +
                decision.explanationBn
        }
    }

    private fun sessionCard(
        session: AccountSession,
        now: Long,
        isAppGoogle: Boolean,
    ): LinearLayout {
        val current = registry ?: MultiAccountRegistry()
        val preset = MultiAccountPresets.findByProvider(session.provider)
        val ownerHash = currentOwnerHash()
        val currentGoogleSessionId = ownerHash?.let {
            FeatureStores.googleSessionIdForOwner(activity, it)
        }
        val isActive = if (isAppGoogle) {
            currentGoogleSessionId == session.id
        } else {
            activeBrowserSessionId == session.id || current.activeId == session.id
        }
        val limit = effectiveLimitState(session, now)
        val card = ui.card()
        val badge = when {
            isAppGoogle && isActive -> "  ·  Signed in"
            !isAppGoogle && activeBrowserSessionId == session.id -> "  ·  Open"
            !isAppGoogle && isActive -> "  ·  Active"
            else -> ""
        }
        card.addView(
            ui.label(
                session.label + badge,
                15f,
                if (isActive) ui.primary else ui.textPrimary,
                bold = true,
            ),
        )
        val detail = StringBuilder()
        detail.append(session.provider)
        if (!isAppGoogle) {
            preset?.startUrl?.let { url ->
                val host = url.removePrefix("https://").removePrefix("http://")
                detail.append(" · ").append(host)
            }
            detail.append(
                if (multiProfileSupported) " · Isolated profile" else " · Shared fallback",
            )
            profileSizesBytes[session.id]?.let { bytes ->
                if (bytes > 0L) {
                    detail.append(" · ").append(WebViewProfiles.formatBytes(bytes))
                }
            }
        }
        if (session.purpose.isNotBlank()) {
            detail.append("\n").append(session.purpose)
        }
        detail.append("\nLimit: ").append(
            when (limit) {
                LimitState.OK -> "OK"
                LimitState.LIMIT_REACHED -> "limit reached (marked by you)"
                LimitState.UNKNOWN -> "unknown"
            },
        )
        detail.append(" · Last used: ").append(formatDate(session.lastUsedAt))
        card.addView(
            ui.label(detail.toString(), 12f, ui.textSecondary),
            ui.matchWrap(topDp = 3),
        )
        if (!isAppGoogle && preset?.usesGoogleSso == true) {
            card.addView(
                ui.label(
                    "Tip: Google login WebView-এ block হলে Browser-এর Cookies " +
                        "button থেকে cookies.txt import করুন।",
                    11f,
                    ui.textSecondary,
                ),
                ui.matchWrap(topDp = 2),
            )
        }

        val row1 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val primaryLabel = when {
            isAppGoogle -> "Switch app account"
            activeBrowserSessionId == session.id -> "Open tab"
            else -> "Open (1-tap)"
        }
        row1.addView(
            ui.pillPrimaryButton(primaryLabel) {
                if (isAppGoogle) {
                    googleSwitchFlow(session)
                } else {
                    openProviderSession(session)
                }
            }.apply {
                contentDescription = "$primaryLabel ${session.label}"
            },
            LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
            ),
        )
        row1.addView(
            ui.pillSecondaryButton(
                if (limit == LimitState.LIMIT_REACHED) "Mark OK" else "Limit hit",
            ) {
                mutate { reg ->
                    if (limit == LimitState.LIMIT_REACHED) {
                        reg.markOk(session.id)
                    } else {
                        reg.markLimitReached(session.id)
                    }
                }
            },
            LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
            ).apply { setMargins(ui.dp(8), 0, 0, 0) },
        )
        card.addView(row1, ui.matchWrap(topDp = 10))

        val row2 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        row2.addView(
            ui.button("Rename") { renameDialog(session) },
            LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
            ),
        )
        if (!isAppGoogle && multiProfileSupported) {
            row2.addView(
                ui.button("Clear data") {
                    val profileName = MultiAccountPresets.profileNameFor(session)
                    ui.confirmDialog(
                        title = "Clear profile data?",
                        message = "Clear cookies and storage for \"${session.label}\" only? " +
                            "You will need to sign in again inside this account tab.",
                        confirmText = "Clear",
                    ) {
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) {
                                WebViewProfiles.clearProfileDataBlocking(profileName)
                            }
                            if (activityAlive(activity)) {
                                toast(
                                    activity,
                                    if (ok) "Cleared data for ${session.label}." else "Could not clear profile data.",
                                )
                                refreshStorageStats()
                            }
                        }
                    }
                },
                LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                ).apply { setMargins(ui.dp(6), 0, 0, 0) },
            )
        }
        row2.addView(
            ui.button("Delete") {
                val msg = if (isAppGoogle) {
                    "\"${session.label}\" will be removed from this list only. " +
                        "The Google account itself is not deleted or signed out."
                } else {
                    "\"${session.label}\" and its isolated WebView profile data " +
                        "(cookies, localStorage, sign-ins for this account only) " +
                        "will be removed. Other accounts are not affected."
                }
                ui.confirmDialog(
                    title = if (isAppGoogle) "Delete from list?" else "Delete account profile?",
                    message = msg,
                    confirmText = "Delete",
                ) {
                    val deleted = mutate { it.remove(session.id) }
                    if (deleted) {
                        if (isAppGoogle) {
                            currentOwnerHash()?.let { owner ->
                                if (FeatureStores.googleSessionIdForOwner(activity, owner) == session.id) {
                                    FeatureStores.clearGoogleOwnerBinding(activity, owner)
                                }
                            }
                        } else {
                            onDeleteSessionProfile?.invoke(session)
                            refreshStorageStats()
                        }
                    }
                }
            },
            LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
            ).apply { setMargins(ui.dp(6), 0, 0, 0) },
        )
        card.addView(row2, ui.matchWrap(topDp = 6))
        return card
    }

    private fun mutate(block: (MultiAccountRegistry) -> Any?): Boolean {
        val current = registry ?: run {
            toast(activity, "Account list is unreadable; nothing changed.")
            return false
        }
        block(current)
        if (!FeatureStores.saveRegistry(activity, current)) {
            toast(activity, "Account list could not be saved.")
            reload()
            render()
            return false
        }
        render()
        return true
    }

    /**
     * One-tap manual switch to a provider account's isolated WebView profile.
     * Records [MultiAccountRegistry.switchManually] explicitly because the
     * user tapped this exact account card.
     */
    private fun openProviderSession(session: AccountSession) {
        val saved = mutate {
            it.switchManually(session.id, System.currentTimeMillis())
        }
        if (!saved) return
        val opener = onOpenSession
        if (opener == null) {
            toast(activity, "Browser profile switching is not wired here.")
            return
        }
        dialog?.dismiss()
        opener(session)
    }

    /**
     * Manual switch for the app's own Firebase/Google identity. Does NOT
     * mutate activeId before the real sign-in finishes — recordCurrentAccount()
     * updates the binding once Firebase confirms the new user.
     */
    private fun googleSwitchFlow(session: AccountSession) {
        val signedIn = currentUser() != null
        val steps = if (signedIn) {
            "1. Tap \"Sign out now\" below.\n" +
                "2. Open Accounts again and tap sign in.\n" +
                "3. Choose \"${session.label}\" in Google's account picker.\n\n" +
                "Your AI provider WebView profiles stay logged in."
        } else {
            "Tap \"Open account picker\" below, then choose " +
                "\"${session.label}\" in Google's account picker."
        }
        val confirm = AlertDialog.Builder(activity)
            .setTitle("Switch app Google account")
            .setMessage(steps)
            .setPositiveButton(
                if (signedIn) "Sign out now" else "Open account picker",
            ) { _, _ ->
                dialog?.dismiss()
                if (signedIn) onSignOut() else onSignIn()
            }
            .setNegativeButton("Cancel", null)
            .show()
        FeaturesUi.track(confirm)
    }

    private fun addDialog(preset: MultiAccountProviderPreset?) {
        if (corrupt) {
            toast(activity, "Account list is unreadable; nothing changed.")
            return
        }
        val existingList = registry?.listSorted().orEmpty()
        val content = ui.contentRoot()
        content.addView(
            ui.label(
                "শুধু লেবেল লিখুন — password বা কোনো গোপন তথ্য " +
                    "কখনো লিখবেন না। Login সরাসরি সেই account-এর আলাদা " +
                    "WebView profile-এ হবে।",
                13f,
                ui.warning,
            ),
            ui.matchWrap(),
        )
        if (preset != null) {
            content.addView(
                ui.label(
                    "Preset URL: ${preset.startUrl}",
                    12f,
                    ui.primary,
                    bold = true,
                ),
                ui.matchWrap(topDp = 6),
            )
            if (preset.usesGoogleSso) {
                content.addView(
                    ui.label(
                        "Note: Google login WebView-এ block হলে Browser-এর " +
                            "Cookies → Import cookies.txt ব্যবহার করুন।",
                        12f,
                        ui.textSecondary,
                    ),
                    ui.matchWrap(topDp = 2),
                )
            }
        }
        val defaultLabel = preset?.let {
            MultiAccountPresets.nextPresetLabel(it, existingList)
        }.orEmpty()
        val labelInput = ui.edit("Label (e.g. Work / Personal)").apply {
            if (defaultLabel.isNotBlank()) setText(defaultLabel)
        }
        val providerInput = ui.edit("Provider (e.g. ChatGPT, Claude, Muse)").apply {
            setText(preset?.displayName ?: "")
        }
        val purposeInput = ui.edit("Purpose (optional, e.g. Work, Personal)")
        content.addView(labelInput, ui.matchWrap(topDp = 10))
        content.addView(providerInput, ui.matchWrap(topDp = 8))
        content.addView(purposeInput, ui.matchWrap(topDp = 8))
        val title = if (preset != null) {
            "Add ${preset.displayName} account"
        } else {
            "Add custom account"
        }
        val positiveText = if (onOpenSession != null) "Add & Open" else "Add"
        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(ui.rootScroll(content))
            .setPositiveButton(positiveText, null)
            .setNegativeButton("Cancel", null)
            .show()
        FeaturesUi.track(dialog)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            ?.setOnClickListener {
                val now = System.currentTimeMillis()
                val newId = "acct-" + UUID.randomUUID().toString().take(12)
                var result: AddSessionResult? = null
                val saved = mutate { reg ->
                    result = reg.createAndAdd(
                        id = newId,
                        label = labelInput.text.toString(),
                        provider = providerInput.text.toString(),
                        purpose = purposeInput.text.toString(),
                        now = now,
                    )
                }
                when (result) {
                    AddSessionResult.ADDED -> if (saved) {
                        dialog.dismiss()
                        val created = registry?.get(newId)
                        if (created != null &&
                            !MultiAccountPresets.isAppGoogleSession(created) &&
                            onOpenSession != null
                        ) {
                            openProviderSession(created)
                        }
                    }
                    AddSessionResult.ACCOUNT_CAP_REACHED -> toast(
                        activity,
                        "List is full (max ${MultiAccountRegistry.MAX_ACCOUNTS}).",
                    )
                    else -> toast(
                        activity,
                        "Check the label and provider — " +
                            "they cannot be empty or too long.",
                    )
                }
            }
    }

    private fun renameDialog(session: AccountSession) {
        val content = ui.contentRoot()
        val labelInput = ui.edit("Label").apply { setText(session.label) }
        content.addView(labelInput, ui.matchWrap())
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Rename")
            .setView(ui.rootScroll(content))
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .show()
        FeaturesUi.track(dialog)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            ?.setOnClickListener {
                var result: RenameSessionResult? = null
                val saved = mutate { reg ->
                    result = reg.rename(
                        session.id,
                        labelInput.text.toString(),
                    )
                }
                if (result == RenameSessionResult.RENAMED && saved) {
                    dialog.dismiss()
                } else if (result != RenameSessionResult.RENAMED) {
                    toast(
                        activity,
                        "Label cannot be empty or too long.",
                    )
                }
            }
    }

    private fun formatDate(ms: Long): String =
        if (ms <= 0L) {
            "never"
        } else {
            SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.US)
                .format(Date(ms))
        }
}

/** "faridahmed@gmail.com" -> "fa***@gmail.com" (label only). */
private fun maskEmail(email: String): String {
    val at = email.indexOf('@')
    if (at <= 0) return email.take(2) + "***"
    val local = email.substring(0, at)
    val domain = email.substring(at + 1)
    val head = local.take(2)
    return "$head***@$domain"
        .take(MultiAccountValidation.MAX_LABEL_LENGTH)
}
