package com.farid.websitebuilder.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.os.Handler
import android.util.Log
import android.os.Looper
import android.speech.RecognizerIntent
import android.view.Gravity
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.EditText
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.farid.websitebuilder.R
import com.farid.websitebuilder.ads.AdManager
import com.farid.websitebuilder.auth.SiteClient
import com.farid.websitebuilder.bg.AgentWorkService
import com.farid.websitebuilder.bg.LiveCallService
import com.farid.websitebuilder.bg.NotificationPermission
import com.farid.websitebuilder.bg.Notifications
import com.farid.websitebuilder.bg.PushTokenRegistrar
import com.farid.websitebuilder.bg.VoiceCommands
import com.farid.websitebuilder.health.ApiHealthChecker
import com.farid.websitebuilder.health.HealthScheduler
import com.farid.websitebuilder.health.HealthUi
import com.farid.websitebuilder.net.ModelCatalog
import com.farid.websitebuilder.net.ModelChoice
import com.farid.websitebuilder.net.ModelChoiceKind
import com.farid.websitebuilder.net.RenderWake
import com.farid.websitebuilder.net.RenderWakeState
import com.farid.websitebuilder.bg.PendingTurnStore
import com.farid.websitebuilder.browser.BrowserFragment
import com.farid.websitebuilder.browser.CookieVault
import com.farid.websitebuilder.browser.WebViewProfiles
import com.farid.websitebuilder.chat.ChatSync
import com.farid.websitebuilder.chat.ChatSyncOutcome
import com.farid.websitebuilder.chat.ChatWorkspaceStore
import com.farid.websitebuilder.chat.ProjectFiles
import com.farid.websitebuilder.chat.ProjectVersions
import com.farid.websitebuilder.chat.SessionStore
import com.farid.websitebuilder.chat.ConfirmationOutcome
import com.farid.websitebuilder.chat.DetailedConfirmationHandler
import com.farid.websitebuilder.chat.McpApprovalLabels
import com.farid.websitebuilder.chat.ToolConfirmationRequest
import com.farid.websitebuilder.connectors.ConnectorConfig
import com.farid.websitebuilder.connectors.ConnectorOAuth
import com.farid.websitebuilder.connectors.ConnectorStore
import com.farid.websitebuilder.connectors.WhatsAppPairingState
import com.farid.websitebuilder.connectors.WhatsAppPairingStore
import com.farid.websitebuilder.connectors.connectorOAuthResultToastBn
import com.farid.websitebuilder.connectors.showWhatsAppPairingDialog
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.App
import com.farid.websitebuilder.core.EngineKind
import com.farid.websitebuilder.core.MessageRole
import com.farid.websitebuilder.core.Prefs
import com.farid.websitebuilder.core.Session
import com.farid.websitebuilder.core.Wiring
import com.farid.websitebuilder.features.AccountSession
import com.farid.websitebuilder.features.FeaturesUi
import com.farid.websitebuilder.features.MultiAccountPresets
import com.farid.websitebuilder.keys.KeyStore
import com.farid.websitebuilder.keys.KeysUi
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume

/**
 * Free-lane switch labels, matching App.freeLanePolicy: off is
 * NOT "only my own keys" — with no usable own key (none added,
 * dead or parked) the keyless free lanes still run as fallback
 * so the app never goes dead; on is free-first for chat only,
 * coding/planning still start on own keys (Hydrogen first).
 */
internal const val FREE_LANES_OFF_LABEL =
    "Off — my own keys only while one is usable; keyless free " +
        "lanes still run if I have no usable own key"
internal const val FREE_LANES_ON_LABEL =
    "On — free lanes first for chat, own keys fallback " +
        "(coding/planning still start on my own keys)"
internal const val FREE_LANES_OFF_TOAST =
    "Free lanes off — your own keys only while one is usable; " +
        "keyless free lanes still run if you have no usable own key."
internal const val FREE_LANES_ON_TOAST =
    "Free lanes are on for chat; coding/planning still start " +
        "on your own keys. Some free lanes may train on " +
        "prompts — replies will be labelled."

/** One rendered row of the header model selector. */
internal data class ModelSelectorRow(
    /** Section header text; non-null only on header rows. */
    val section: String?,
    /** The model; null only on header rows. */
    val choice: ModelChoice?,
    val selected: Boolean = false,
)

/**
 * Group + filter the model catalog for the selector dialog.
 * The flat single-choice list had no sections, no search and
 * never scrolled to the pinned model, so with every free lane +
 * own-key Gemini/Groq/OpenRouter + live model listed the pin
 * was effectively unfindable. Pure, so it is unit-testable.
 * A stale pin (model left the catalog) selects Auto, matching
 * [ModelCatalog.headerLabel].
 */
internal fun buildModelSelectorRows(
    choices: List<ModelChoice>,
    query: String,
    pinnedProvider: String,
    pinnedModel: String,
): List<ModelSelectorRow> {
    val pinKnown = choices.any { choice ->
        choice.ref != null &&
            choice.ref.providerId == pinnedProvider &&
            choice.ref.model == pinnedModel
    }
    fun sectionOf(choice: ModelChoice): String = when (choice.kind) {
        ModelChoiceKind.AUTO -> "Auto"
        ModelChoiceKind.FREE -> "Free lanes (no key needed)"
        ModelChoiceKind.OWN -> "Your keys · " +
            choice.detail.substringAfter("·", "Own key").trim()
        ModelChoiceKind.LIVE -> "Live call models"
    }
    val tokens = query.trim().lowercase(Locale.ROOT)
        .split(Regex("\\s+")).filter { it.isNotEmpty() }
    val rows = mutableListOf<ModelSelectorRow>()
    var lastSection: String? = null
    for (choice in choices) {
        val haystack = listOf(
            choice.title, choice.detail, choice.kind.name,
            choice.ref?.providerId.orEmpty(),
            choice.ref?.model.orEmpty(),
        ).joinToString(" ").lowercase(Locale.ROOT)
        if (!tokens.all { it in haystack }) continue
        val section = sectionOf(choice)
        if (section != lastSection) {
            rows += ModelSelectorRow(section = section, choice = null)
            lastSection = section
        }
        val selected = if (choice.ref == null) {
            !pinKnown
        } else {
            choice.ref.providerId == pinnedProvider &&
                choice.ref.model == pinnedModel
        }
        rows += ModelSelectorRow(null, choice, selected)
    }
    return rows
}

/**
 * মূল স্ক্রিন (S9): ড্রয়ারে সেশন, ট্যাব চ্যাট/প্রিভিউ/ফাইল/ব্রাউজার/কী/কানেক্টর,
 * উপরের বারে শুধু 📞 কল আইকন (বড় কল প্যানেল লুকানো), মোড বাছাই, কম্পোজার।
 * বাংলা-প্রথম, 360px, ডার্ক থিম (res/values-এর থিম/রং/স্ট্রিং ব্যবহার করে)।
 *
 * ## আলগা সংযোগ (loose wiring) — অন্য স্লাইসের সঙ্গে চুক্তি
 * সরাসরি ক্লাস-নির্ভরতা নেই; সব যোগাযোগ Intent/Broadcast দিয়ে, যাতে
 * chat/SessionStore ও bg স্লাইস আলাদাভাবে বদলালেও UI ভাঙে না।
 *
 * UI → bg/AgentWorkService (startForegroundService, class name দিয়ে;
 * bg স্লাইসের আসল action/extras-ই ব্যবহার করা হয়েছে):
 *  - আগে broadcast [ACTION_SEND_MESSAGE] (extras: session_id, text, mode;
 *    mode: "coder" | "general" | "image" | "search") — chat স্লাইস এখান থেকে
 *    বার্তাটি SessionStore-এ তুলে রাখবে, কারণ সার্ভিস শুধু id নেয়।
 *  - তারপর service action "com.farid.websitebuilder.bg.AGENT_START",
 *    extras: job_id, chat_id (=session_id), label, text, mode, session_id
 *  - থামাতে service action "com.farid.websitebuilder.bg.AGENT_STOP"
 * UI → bg/LiveCallService (bg স্লাইসের আসল action):
 *  - "com.farid.websitebuilder.bg.CALL_START" / "...CALL_END" /
 *    "...CALL_TOGGLE_MUTE" (startService, class name দিয়ে)
 *  - push-to-talk-এর জন্য broadcast [ACTION_CALL_CONTROL],
 *    extra control: "ptt_down"|"ptt_up" (সার্ভিসে PTT action এখনো নেই)
 *
 * bg/chat → UI (broadcast, প্যাকেজের ভিতরে):
 *  - [ACTION_AGENT_EVENT] extras: type, session_id, text, title, detail,
 *    status, step_id, options (StringArray),
 *    trains_on_prompts (Boolean, assistant/error-এ ফ্রি লেনের লেবেল চিপ)
 *    type: "assistant" | "tool" | "status" | "error" | "done"
 *    status (tool/status-এর জন্য): "running"|"done"|"failed"|"info" বা মুক্ত লেখা
 *  - [ACTION_SESSIONS_CHANGED] extra: sessions_json
 *    (JSON array: [{"id":..,"title":..,"updated_at":..}]) — chat/SessionStore
 *    পাঠালে ড্রয়ার সেটাই দেখায়; না পাঠালে UI নিজের SharedPreferences ক্যাশ ব্যবহার করে।
 *  - [ACTION_CALL_STATE] extras: state ("connecting"|"listening"|"speaking"|"ended"|"failed"),
 *    transcript (ঐচ্ছিক)
 *  - [ACTION_PREVIEW_REFRESH] — প্রিভিউ ফ্র্যাগমেন্ট রিলোড হয়।
 *
 * ধারণা (assumptions):
 *  - AndroidManifest-এ .ui.MainActivity (launcher + websitebuilder://oauth
 *    deep link), .bg.AgentWorkService, .bg.LiveCallService ও
 *    .bg.BootReceiver ঘোষিত আছে; ব্রিজ/ব্রডকাস্ট ওয়্যারিং core/App-এ।
 *  - PreviewFragment এই প্যাকেজেই আছে (ui স্লাইস); ফাইল/ব্রাউজার/কী/কানেক্টর
 *    ফ্র্যাগমেন্ট থাকলে reflection দিয়ে বসে (নিচের candidate নামগুলো),
 *    না থাকলে বাংলা প্লেসহোল্ডার দেখায় — কোনোটিতেই ক্র্যাশ নয়।
 *  - সেশন/বার্তার স্থায়ী সত্য chat/SessionStore-এর কাছে; এখানকার prefs শুধু
 *    UI ক্যাশ, যাতে সার্ভিস না থাকলেও স্ক্রিন খালি না দেখায়।
 */
class MainActivity : AppCompatActivity() {

    private data class UiSession(val id: String, var title: String, var updatedAt: Long)

    private lateinit var drawer: DrawerLayout
    private lateinit var tabLayout: TabLayout
    private lateinit var rvChat: RecyclerView
    private lateinit var emptyChat: View
    private lateinit var etComposer: EditText
    private lateinit var btnSend: ImageButton
    private var lastPreviewSubTab: Int = TAB_PREVIEW
    private var syncingTabBar: Boolean = false
    private var previewFilesHeader: View? = null
    private var btnPreviewModePreview: TextView? = null
    private var btnPreviewModeFiles: TextView? = null
    private var settingsSubpageHeader: View? = null
    private var tvSettingsSubpageTitle: TextView? = null
    private lateinit var tvStatus: TextView
    private lateinit var tvTitle: TextView
    private lateinit var tvModel: TextView
    private lateinit var avatarHeader: AvatarView

    /** Drawer side menu (installed in setupDrawer, replaces old panel). */
    private var sideMenu: SideMenuView? = null

    /** "Is working" bottom sheet, while open (header avatar tap). */
    private var workingPanel: WorkingPanelHandle? = null
    /** Uid the open working panel captured (stale-panel check). */
    private var workingPanelUid: String? = null

    /** Account actually changed: ui-only empty chats and one-turn
     *  approvals belong to the old account; never carry them into
     *  the next account's drawer (M9/L2). */
    private fun clearAccountScopedUiState() {
        if (uiOnlySessionIds.isNotEmpty()) {
            uiOnlySessionIds.clear()
            persistSessionSets()
        }
        approveEditsNextTurn.clear()
        // Parity UI H2: drawer search/selection/WhatsApp override
        // belonged to the previous account; spaces themselves are
        // owner-scoped in SpaceStore and reload on its refresh.
        sideMenu?.resetForAccountChange()
        // Feature dialogs hold the previous account's notes /
        // registry view and any running broadcast: drop them.
        // Owner-scoped stores re-read under the new account.
        FeaturesUi.onAccountChanged()
    }

    // Field, so the photo-picker launcher registers before STARTED.
    private val avatarPicker = AvatarPickerController(this) {
        refreshAvatars()
    }

    // Google account picker for Firebase sign-in (WorkingPanel identity
    // tab). Field, so the launcher registers before STARTED.
    private val signInLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result -> onSignInResult(result.data) }

    // Encrypted-backup SAF pickers (features/FeaturesUi). Fields,
    // so the launchers register before STARTED. Explicit
    // ACTION_CREATE_DOCUMENT / ACTION_OPEN_DOCUMENT intents are
    // built in launchBackupCreate/launchBackupOpen below.
    private val backupCreateLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        FeaturesUi.handleExportUri(
            this,
            if (result.resultCode == Activity.RESULT_OK) {
                result.data?.data
            } else {
                null
            },
        )
    }

    private val backupOpenLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        FeaturesUi.handleImportUri(
            this,
            if (result.resultCode == Activity.RESULT_OK) {
                result.data?.data
            } else {
                null
            },
            launchCreateDocument = { fileName ->
                launchBackupCreate(fileName)
            },
            launchOpenDocument = { launchBackupOpen() },
        )
    }

    /** Unsent composer text per chat session: in-memory cache only.
     *  The single durable store is the chat workspace via
     *  ChatSync.saveDraft/draftFor (the store sync pushes/pulls);
     *  the old ui-prefs drafts_json mirror is migrated once and
     *  deleted. Attachment chips are durable per chat too:
     *  AttachmentPicker persists them in the chat workspace. */
    // composerDrafts / persistedDraftIds / pendingDeleteDrafts are
    // companion (process) state: a delete finishing after a recreate
    // must restore into the live instance's cache, not a dead one.
    /** Per-session draft-save debounce jobs. */
    private val draftSaveJobs = mutableMapOf<String, Job>()
    /** Per-session message-cache persist jobs (cancel on delete). */
    private val cachePersistJobs =
        ConcurrentHashMap<String, MutableSet<Job>>()
    // approveEditsNextTurn / modeBySession: companion state (a
    // recreate must not evaporate the approval or let a dead
    // instance's mode snapshot overwrite the live one).
    private var paintModes: (() -> Unit)? = null

    /** Chats deleted here: late events / merges must not resurrect
     *  them. Persisted so a kill mid-delete still retries the
     *  ChatSync tombstone + workspace delete on next launch. */
    // deletedSessionIds: companion state (H4) — a dead instance's
    // stale snapshot must never overwrite the live instance's set.

    /** Open confirmation dialog + its chat, so delete/stop of that
     *  chat dismisses (denies) it instead of leaving it tappable. */
    private var activeConfirmationDialog: AlertDialog? = null
    private var activeConfirmationSessionId: String? = null

    /** UI-only empty chats the store does not know yet; sessions-changed
     *  merges keep only these, so a chat deleted elsewhere stays gone. */
    // uiOnlySessionIds: companion state, same reason as deleted.

    /** Tool-step cards per chat, kept across chat switches in-process
     *  (current chat's also ride saved-instance state). */
    // toolStepsBySession: companion (delete-outcome restore).

    /** In-memory prefs message cache per chat (write-through, debounced). */
    private val messageCache =
        ConcurrentHashMap<String, MutableList<ChatItem.Message>>()
    /** Bumped when a chat's cache is deleted/pruned, so a queued
     *  cache write from before cannot recreate messages_<id>. */
    private val cacheGenerations = ConcurrentHashMap<String, Int>()

    /** Last SessionStore list read off the main thread; drawer/panel
     *  providers serve this instead of reading disk per refresh. */
    @Volatile
    private var cachedStoredSessions: List<Session> = emptyList()

    /** Immutable UI-session snapshot for drawer/panel providers,
     *  which may run off the main thread; never serve the live
     *  [sessions] list to them (ConcurrentModificationException). */
    @Volatile
    private var uiSessionSnapshot: List<Session> = emptyList()

    /** Owner uid hash per stored chat ("" = unowned), refreshed with
     *  the stored list; drives delete ownership + sign-out pruning. */
    @Volatile
    private var ownerHashBySession: Map<String, String> = emptyMap()

    /** Owner hash per chat as last persisted in the sessions list;
     *  survives cold start so loadSessions can drop another
     *  account's chats before the first refresh lands. */
    private val sessionOwnerCache = ConcurrentHashMap<String, String>()

    /** Generation guard for stored-session refreshes. */
    private var refreshGeneration = 0

    /** Bumped on every user chat switch; a late notification-tap
     *  resolution must not yank the user back. */
    private var navigationGeneration = 0

    /** Chat whose items the adapter currently shows. */
    private var displayedSessionId: String = ""

    /** Per-chat status line; never leak chat A's done/error to B. */
    private val statusBySession = mutableMapOf<String, String>()

    /** Uid last seen by onResume (rehost/refresh on change). */
    private var lastSeenUid: String? = null

    private var browserRehostGeneration = 0
    @Volatile
    private var browserRehostInFlight = false
    private var lastShownTab = -1

    /** Project folder path per chat, resolved off the main thread. */
    private val projectPathCache = mutableMapOf<String, String>()

    /** Generation guard for async message loads (fast chat switching). */
    private var loadGeneration = 0

    /** Dialogs this activity showed; dismissed in onDestroy so a
     *  recreate never leaks a window bound to a dead activity. */
    private val openDialogs = mutableListOf<AlertDialog>()

    /**
     * Confirmer for destructive/external agent tools (audit C1),
     * registered in Wiring for this activity's lifetime. Fail
     * closed: not resumed (background-service turn, screen off,
     * another app in front), dismissal, destroy and the engine's
     * timeout all deny — the tool result tells the model honestly
     * instead of the action running unseen.
     */
    private val confirmationHandler = object : DetailedConfirmationHandler {
        override suspend fun confirmDetailed(
            request: ToolConfirmationRequest,
        ): ConfirmationOutcome {
            val toastKey = request.sessionId + "|" +
                request.toolName + "|" + request.turnId
            if (confirmationMutex.isLocked &&
                confirmationQueueToasted.add(toastKey)
            ) {
                // A second destructive tool waits behind the open
                // dialog; name it, once, instead of timing out
                // unseen behind a generic repeated toast (M10).
                runOnUiThread {
                    if (!isDestroyed) {
                        val title = sessions
                            .firstOrNull { it.id == request.sessionId }
                            ?.title
                            ?: cachedStoredSessions
                                .firstOrNull {
                                    it.id == request.sessionId
                                }?.title
                            ?: "Another chat"
                        toast(
                            "Waiting for permission: $title — " +
                                request.toolName,
                        )
                    }
                }
            }
            try {
                return confirmationMutex.withLock {
                    confirmToolAction(request)
                }
            } finally {
                confirmationQueueToasted.remove(toastKey)
            }
        }
    }

    /** Dismiss (deny) the open confirmation if it belongs to
     *  [sessionId] — delete/stop of that chat must not leave a
     *  tappable approval that runs the tool afterwards. */
    private fun dismissConfirmationFor(
        sessionId: String,
        deny: Boolean = true,
    ) {
        if (deny) confirmationDeniedSessionIds.add(sessionId)
        if (activeConfirmationSessionId == sessionId) {
            runOnUiThread {
                runCatching { activeConfirmationDialog?.dismiss() }
            }
        }
    }

    // lastKnownKeyCount: companion AtomicInteger (L5 race).

    /** Uid the hosted browser fragment's cookie vault is keyed by. */
    private var browserUid: String = "local"
    private var browserSessionId: String? = null
    private var browserProfileName: String? = null
    private var browserProfileOwnerUid: String? = null
    private var registeredBrowserController:
        com.farid.websitebuilder.browser.BrowserController? = null

    /** True while stopped with agent events pending a reload. */
    private var eventsMissedWhileStopped = false

    /** Scroll anchor restored after recreation instead of jumping
     *  to the bottom. */
    private var pendingScrollPosition = -1
    private var pendingScrollOffset = 0

    private lateinit var chatAdapter: ChatAdapter

    /** Composer "+" ছবি/ফাইল সংযুক্তি (setupComposer-এ তৈরি)। */
    private var attachmentPicker: AttachmentPicker? = null

    /** Persisted slice rows restored for the open chat; read by
     *  the working panel through its restoredSlices hook. */
    private var restoredSliceStates:
        List<com.farid.websitebuilder.agents.SliceState> = emptyList()
    private var restoredSliceSessionId: String = ""

    /**
     * Activity-feed hook (see setupActivityFeed): retained for
     * event/session call sites; in-chat activity is the grouped
     * Action history card, full detail the is-working panel —
     * never a feed pinned over the chat.
     */
    private var refreshActivityFeed: ((Boolean) -> Unit)? = null

    /** Night-mode mask at creation/last config change (theme flip). */
    private var lastNightMode: Int = Configuration.UI_MODE_NIGHT_UNDEFINED

    private val sessions = mutableListOf<UiSession>()
    private var currentSessionId: String = ""
    private var currentMode: String = MODE_CODER

    /** True only while the OPEN chat's turn runs (Send/Stop state).
     *  Another chat running shows a passive status, never Stop. */
    private var agentWorking = false

    /** Chat the service says is running right now, or null. */
    private var runningChatId: String? = null

    /**
     * Chat whose turn just ended (done/error/cancel), with how.
     * The done/error broadcast can land before the service-state
     * collector clears [runningChatId]; without this marker the
     * thinking-row sync in [refreshWorkingUi] would re-show a
     * fresh running row after finishing it. Cleared on the next
     * send, live-call user turn, or new running job for the chat.
     */
    private var thinkingFinishedSessionId: String? = null
    private var thinkingFinishedFailed = false
    private var thinkingFinishedCancelled = false
    private var thinkingFinishedError: String = ""

    private fun markThinkingFinished(
        sessionId: String,
        failed: Boolean = false,
        cancelled: Boolean = false,
        errorSummary: String = "",
    ) {
        thinkingFinishedSessionId = sessionId
        thinkingFinishedFailed = failed
        thinkingFinishedCancelled = cancelled
        thinkingFinishedError = errorSummary
    }

    private fun clearThinkingFinished(sessionId: String) {
        if (thinkingFinishedSessionId == sessionId) {
            thinkingFinishedSessionId = null
            thinkingFinishedFailed = false
            thinkingFinishedCancelled = false
            thinkingFinishedError = ""
        }
    }

    /** Chats with a turn sent from here not yet confirmed finished
     *  (covers the gap before the service state flow catches up and
     *  turns queued behind another chat's). */
    // localWorkingChatIds / localWorkingSinceMs: companion (M6) —
    // a recreate during a queued turn must still show queued state,
    // or a second send overwrites the retained turn.

    /** Last send that never reached the service, per chat: a re-send
     *  of the same text must not duplicate the user bubble. Expires:
     *  a genuine identical send much later is a new bubble. */
    private val failedSendTextBySession =
        mutableMapOf<String, Pair<String, Long>>()

    private val watchdogJobs = mutableMapOf<String, Job>()

    // লাইভ কল অবস্থা। কল UI: উপরের বারে শুধু 📞 আইকন (btnCallTop);
    // ট্যাপে চ্যাটের ভিতরে কল প্যানেল খোলে, বড় পিন-প্যানেল ডিফল্টে লুকানো।
    private var callPanel: CallPanel? = null

    /** Deleted chat a stopping call is still bound to, until the
     *  service reports ended (then App.activeCallSessionId clears). */
    private var tombstonedCallSessionId: String? = null
    private var callActive = false
    private var callMuted = false
    private var callStartedAtMs = 0L
    /** POST_NOTIFICATIONS ask deferred until the service confirms
     *  inCall (see startCall): asking in the same breath as
     *  startForegroundService backgrounds this activity before the
     *  async promotion runs, and the while-in-use mic FGS is refused. */
    private var pendingCallNotificationAsk = false
    /** Session the unconfirmed-start watchdog below is guarding. */
    private var callStartWatchdogSessionId: String? = null
    /**
     * Unconfirmed-start watchdog: callActive is painted optimistically
     * when the FGS start is fired. If promotion is refused the service
     * never enters inCall; without this (and the service's terminal
     * state emission) the latch stayed true forever and every later
     * phone-icon tap only reopened the panel instead of retrying.
     */
    private val callStartWatchdog = object : Runnable {
        override fun run() {
            if (!VoiceCommands.shouldClearUnconfirmedCall(
                    optimisticActive = callActive,
                    serviceInCall = LiveCallService.state.value.inCall,
                    startedAtMs = callStartedAtMs,
                    nowMs = System.currentTimeMillis(),
                )
            ) return
            callActive = false
            pendingCallNotificationAsk = false
            val sessionId = callStartWatchdogSessionId
            callStartWatchdogSessionId = null
            if (sessionId != null && App.activeCallSessionId == sessionId) {
                App.activeCallSessionId = null
            }
            timerHandler.removeCallbacks(timerTick)
            paintCallPanel()
            setCallStatus(getString(R.string.call_failed))
            toast(
                getString(R.string.call_failed) +
                    " — tap the phone icon to try again."
            )
        }
    }
    private val timerHandler = Handler(Looper.getMainLooper())
    private var tvCallTimer: TextView? = null
    private val timerTick = object : Runnable {
        override fun run() {
            if (!callActive) return
            // No 1s wakeups while stopped; onStart reposts the tick.
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                return
            }
            val sec = ((System.currentTimeMillis() - callStartedAtMs) / 1000).coerceAtLeast(0)
            tvCallTimer?.text =
                String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60)
            timerHandler.postDelayed(this, 1000)
        }
    }

    private val hostedTabs = mutableSetOf<Int>()
    private var currentTab = TAB_CHAT

    /** True while the browser tab is showing because the user
     *  tapped Open browser on the in-chat browser card: system
     *  Back then returns to the chat (the browser toolbar still
     *  offers web-history back). Cleared by any manual move off
     *  the browser tab. */
    @Volatile
    private var browserAutoSurfaced = false

    // In-chat browser card (activity_main browserCard): shown over
    // the chat when the agent browses, instead of switching tabs.
    // Views are bound in setupBrowserCard; null only before that.
    private var browserCard: View? = null
    private var tvBrowserCardStatus: TextView? = null
    private var tvBrowserCardTitle: TextView? = null
    private var tvBrowserCardUrl: TextView? = null
    private var btnBrowserCardTakeOver: Button? = null
    private val browserCardHandler = Handler(Looper.getMainLooper())

    /** 1s card refresh while it is visible on the chat tab AND
     *  the agent is working. Self-stops (no repost) when hidden,
     *  off the chat tab, stopped, or the agent is idle — paused
     *  or not, the card keeps its last (neutral/paused) repaint
     *  instead of polling forever behind a static card or
     *  claiming browsing after the turn ended. showTab return to
     *  chat / onStart / onResume / a fresh agent surface restart
     *  it (one immediate repaint; looping only while working, so
     *  a pause toggled in the Browser tab syncs on return),
     *  onDestroy removes it. */
    private val browserCardTick = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed ||
                currentTab != TAB_CHAT ||
                browserCard?.visibility != View.VISIBLE ||
                !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            ) {
                return
            }
            refreshBrowserCard()
            // Idle (incl. paused): the repaint above is the last
            // one until a restart path above fires — no indefinite
            // 1s polling. Card stays visible; Open browser works.
            if (agentWorking) {
                browserCardHandler.postDelayed(this, 1000)
            }
        }
    }

    /** Stable identity so onDestroy only unregisters our own hook. */
    private val browserSurfaceHandler: () -> Boolean =
        { surfaceBrowserTabForAgent() }
    private var previewFragment: PreviewFragment? = null
    private var browserFragment: BrowserFragment? = null

    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }

    private val notificationPermissionLauncher =
        NotificationPermission.register(this) { }

    private val eventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent ?: return
            // No UI mutation while stopped, any branch: one reload
            // on resume instead (agent events already did this).
            if (intent.action != ACTION_AGENT_EVENT &&
                !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            ) {
                eventsMissedWhileStopped = true
                return
            }
            when (intent.action) {
                ACTION_AGENT_EVENT -> onAgentEvent(intent)
                ACTION_SESSIONS_CHANGED -> onSessionsChanged(intent)
                ACTION_CALL_STATE -> onCallState(intent)
                ACTION_PREVIEW_REFRESH -> {
                    previewFragment?.refresh()
                    refreshFilesFragment()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Theme before super: setDefaultNightMode after creation can
        // schedule a recreate of the just-created activity.
        applySavedTheme()
        super.onCreate(savedInstanceState)
        // Before any turn can start from this activity: destructive
        // tools confirm through this handler (see Wiring).
        Wiring.confirmationHandler = confirmationHandler
        Wiring.browserSurfaceHandler = browserSurfaceHandler
        lastNightMode = resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK
        setContentView(R.layout.activity_main)
        // AdMob banner below composer + interstitial preload (real IDs
        // in release, Google test IDs in debug; see ads/AdManager.kt).
        AdManager.init(this, findViewById(R.id.adContainer))

        drawer = findViewById(R.id.drawerLayout)
        tabLayout = findViewById(R.id.tabLayout)
        rvChat = findViewById(R.id.rvChat)
        emptyChat = findViewById(R.id.emptyChat)
        etComposer = findViewById(R.id.etComposer)
        btnSend = findViewById(R.id.btnSend)
        tvStatus = findViewById(R.id.tvStatus)
        tvTitle = findViewById(R.id.tvTitle)
        tvModel = findViewById(R.id.tvModel)
        findViewById<ImageButton>(R.id.btnSettingsTop)?.setOnClickListener {
            showSettingsDialog()
        }
        previewFilesHeader = findViewById(R.id.previewFilesHeader)
        btnPreviewModePreview = findViewById(R.id.btnPreviewModePreview)
        btnPreviewModeFiles = findViewById(R.id.btnPreviewModeFiles)
        btnPreviewModePreview?.setOnClickListener {
            lastPreviewSubTab = TAB_PREVIEW
            showTab(TAB_PREVIEW)
        }
        btnPreviewModeFiles?.setOnClickListener {
            lastPreviewSubTab = TAB_FILES
            showTab(TAB_FILES)
        }
        settingsSubpageHeader = findViewById(R.id.settingsSubpageHeader)
        tvSettingsSubpageTitle = findViewById(R.id.tvSettingsSubpageTitle)
        findViewById<ImageButton>(R.id.btnSettingsSubpageBack)?.setOnClickListener {
            navigateToPage(TAB_CHAT)
        }
        bindStarterPromptPill(R.id.btnStarterLanding, R.string.starter_landing_prompt)
        bindStarterPromptPill(R.id.btnStarterPortfolio, R.string.starter_portfolio_prompt)
        bindStarterPromptPill(R.id.btnStarterShop, R.string.starter_shop_prompt)
        tvModel.setOnClickListener { showModelSelector() }
        // The status line is a tap target for the is-working
        // panel (full detail), like the header/bubble avatars;
        // grouped Action history cards sit in the transcript.
        tvStatus.isClickable = true
        tvStatus.isFocusable = true
        tvStatus.contentDescription =
            "Status — tap to see what the assistant is doing"
        tvStatus.setOnClickListener { showWorkingPanel() }
        refreshModelLabel()
        avatarHeader = findViewById(R.id.avatarHeader)
        avatarHeader.showStatusDot = true
        avatarHeader.isWorking = agentWorking
        avatarHeader.setOnClickListener { showWorkingPanel() }
        // Long-press jumps straight to avatar set/change; a plain tap
        // keeps opening the working panel (badge/identity tab there
        // offer the same picker for discoverability).
        avatarHeader.setOnLongClickListener {
            avatarPicker.showDialog()
            true
        }
        refreshAvatars()
        tvCallTimer = findViewById(R.id.tvCallTimer)

        loadPersistedUiState()
        loadSessions()
        // Before setupTabs: restored tab fragments must be re-bound,
        // not replaced by freshly hosted ones.
        restoreHostedFragments()
        // Recreation restores tab/session/scroll/tool steps; a fresh
        // launch falls back to the last tab the user left open.
        if (savedInstanceState != null) {
            restoreInstanceState(savedInstanceState)
        } else {
            currentTab = prefs.getInt(KEY_LAST_TAB, -1)
                .takeIf { it in TAB_CHAT..TAB_CONNECTORS }
                ?: when (Prefs.get(this).lastTab) {
                    Prefs.TAB_PREVIEW -> TAB_PREVIEW
                    Prefs.TAB_ARTIFACTS -> TAB_FILES
                    Prefs.TAB_BROWSER -> TAB_BROWSER
                    else -> TAB_CHAT
                }
        }
        setupChat()
        setupDrawer()
        // Before setupTabs: its first showTab already starts/stops
        // the card refresh, so the card views must be bound.
        setupBrowserCard()
        setupTabs()
        setupModes()
        setupComposer()
        setupLiveCallPanel()
        registerEventReceiver()
        observeServiceStates()
        setupStartupServices()
        setupBackPress()
        // 📞 আইকন (btnCallTop) + চ্যাটের ভিতরে কল প্যানেল। setupBackPress()-এর
        // পরে বসাতে হয় (Back callback LIFO — কল স্ক্রিনের minimize আগে
        // জিততে হবে)। আইকন ট্যাপে: কল না চললে startCall(), চললে কল
        // স্ক্রিন আবার খোলে; কল শেষে স্ক্রিন বন্ধ হয়ে শুধু আইকন থাকে।
        // ব্যাকগ্রাউন্ড সার্ভিস/নোটিফিকেশন আগের মতোই (LiveCallService)।
        callPanel = CallPanel.install(this) { startCall() }
        // Browser tab hosted eagerly (page stays hidden): the agent's
        // browse_* tools drive its WebView through Wiring, so the
        // controller must exist before the first turn, not only after
        // the user happens to open the tab.
        hostTabFragment(TAB_BROWSER)
        // Eager host runs after setupTabs' first showTab, so seed
        // the visibility hook for the tab actually showing.
        browserFragment?.setBrowserVisible(currentTab == TAB_BROWSER)
        // OAuth deep link only on a fresh launch: on recreation the same
        // intent returns, but its code/state are already consumed.
        handleLaunchIntent(intent, freshLaunch = savedInstanceState == null)
        selectSession(currentSessionId, closeDrawer = false)
        // Seed local-working from the service (BG-04): after
        // process death the companion set is empty but queued /
        // deferred jobs survive in the service state — without
        // seeding, those chats show Send and invite a duplicate
        // send. Deferred entries get cleared by their watchdog
        // with the resume message; queued keep waiting.
        runCatching {
            val serviceState = AgentWorkService.state.value
            (serviceState.queuedChatIds + serviceState.deferredChatIds)
                .forEach { chatId ->
                    if (chatId.isNotBlank() &&
                        chatId !in deletedSessionIds
                    ) {
                        localWorkingChatIds.add(chatId)
                        localWorkingSinceMs.putIfAbsent(
                            chatId, System.currentTimeMillis(),
                        )
                    }
                }
        }
        // Recreate during queued turns: re-arm their watchdogs.
        localWorkingChatIds.forEach { watchLocalWorking(it) }
        loadDraftAsync(currentSessionId)
        refreshWorkingUi()
        if (savedInstanceState?.getBoolean(STATE_DRAWER_OPEN) == true) {
            drawer.openDrawer(Gravity.START)
        }
        // Retry any delete a kill interrupted (tombstone + workspace).
        if (deletedSessionIds.isNotEmpty()) {
            val retry = deletedSessionIds.toList()
            appScope.launch {
                retry.forEach { id -> deleteChatEverywhere(id) }
            }
        }
        refreshStoredSessionsAsync()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_TAB, currentTab)
        outState.putString(STATE_SESSION, currentSessionId)
        outState.putBoolean(
            STATE_DRAWER_OPEN,
            ::drawer.isInitialized && drawer.isDrawerOpen(Gravity.START),
        )
        val layoutManager = rvChat.layoutManager as? LinearLayoutManager
        val first = layoutManager?.findFirstVisibleItemPosition() ?: -1
        outState.putInt(STATE_SCROLL_POS, first)
        outState.putInt(
            STATE_SCROLL_OFFSET,
            if (first >= 0) {
                layoutManager?.findViewByPosition(first)?.top ?: 0
            } else {
                0
            },
        )
        val steps = JSONArray()
        if (::chatAdapter.isInitialized) {
            // Capped: unbounded steps with full details risk
            // TransactionTooLargeException on save.
            chatAdapter.toolSteps().takeLast(30).forEach { step ->
                val obj = JSONObject()
                    .put("id", step.id)
                    .put("title", step.title.take(200))
                    .put("detail", step.detail.take(500))
                    .put("status", step.status.name)
                    .put("cancelled", step.cancelled)
                    // INPUT/RESULT/ERROR boxes survive a recreate
                    // too, capped tighter than the live broadcast
                    // so 30 steps cannot blow the saved-state
                    // transaction.
                    .put("toolName", step.toolName.take(200))
                    .put("arguments", step.argumentsSummary.take(500))
                    .put("result", step.resultSummary.take(500))
                    .put("error", step.errorSummary.take(500))
                // Timestamps place the step in its turn's Action
                // history card after a recreate (submit
                // interleaves by time); without them restored
                // steps merge at the bottom.
                step.startedAtMs?.let { obj.put("startedAt", it) }
                step.finishedAtMs?.let { obj.put("finishedAt", it) }
                steps.put(obj)
            }
        }
        outState.putString(STATE_TOOL_STEPS, steps.toString())
    }

    private fun restoreInstanceState(state: Bundle) {
        currentTab = state.getInt(STATE_TAB, TAB_CHAT)
            .coerceIn(TAB_CHAT, TAB_CONNECTORS)
        state.getString(STATE_SESSION)
            ?.takeIf { id -> sessions.any { it.id == id } }
            ?.let { currentSessionId = it }
        pendingScrollPosition = state.getInt(STATE_SCROLL_POS, -1)
        pendingScrollOffset = state.getInt(STATE_SCROLL_OFFSET, 0)
        runCatching {
            val array = JSONArray(state.getString(STATE_TOOL_STEPS) ?: "[]")
            val steps = mutableListOf<ChatItem.ToolStep>()
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                steps.add(
                    ChatItem.ToolStep(
                        // Blank/duplicate ids break DiffUtil and
                        // stable-id identity; regenerate.
                        id = obj.optString("id")
                            .takeIf { it.isNotBlank() }
                            ?: UUID.randomUUID().toString(),
                        title = obj.optString("title"),
                        detail = obj.optString("detail"),
                        toolName = obj.optString("toolName"),
                        argumentsSummary = obj.optString("arguments"),
                        resultSummary = obj.optString("result"),
                        errorSummary = obj.optString("error"),
                        status = runCatching {
                            ChatItem.ToolStatus.valueOf(obj.optString("status"))
                        }.getOrDefault(ChatItem.ToolStatus.INFO),
                        cancelled = obj.optBoolean("cancelled", false),
                        startedAtMs = obj.optLong("startedAt")
                            .takeIf { it > 0L },
                        finishedAtMs = obj.optLong("finishedAt")
                            .takeIf { it > 0L },
                    )
                )
            }
            if (steps.isNotEmpty() && currentSessionId.isNotBlank()) {
                ActionHistoryRestore.stashSteps(
                    toolStepsBySession, currentSessionId, steps,
                )
            }
        }
    }

    /** Modes/deleted/ui-only sets from ui prefs; legacy drafts
     *  migrate once into the workspace store (see below). */
    private fun loadPersistedUiState() {
        runCatching {
            val raw = prefs.getString(KEY_DRAFTS, null)
            if (raw != null) {
                val drafts = JSONObject(raw)
                val migrated = mutableMapOf<String, String>()
                drafts.keys().forEach { id ->
                    drafts.optString(id).takeIf { it.isNotEmpty() }
                        ?.let { migrated[id] = it }
                }
                // No ungated in-memory preload: a foreign chat's
                // draft must not render in the composer. Migrated
                // drafts load back through draftFor (owner-gated).
                // Once per account per process, not per recreate.
                val ownerKey = runCatching {
                    ChatSync(applicationContext).currentOwnerHash()
                }.getOrNull() ?: ""
                val shouldRun = synchronized(persistLock) {
                    if (draftMigrationOwner == ownerKey) {
                        false
                    } else {
                        draftMigrationOwner = ownerKey
                        true
                    }
                }
                if (shouldRun && migrated.isNotEmpty()) {
                    val appContext = applicationContext
                    appScope.launch {
                        val sync = ChatSync(appContext)
                        val remaining = mutableMapOf<String, String>()
                        migrated.forEach { (id, text) ->
                            // A newer workspace draft wins; never
                            // overwrite it with the stale mirror.
                            val existing = runCatching {
                                sync.draftFor(id)
                            }.getOrDefault("")
                            when {
                                existing.isNotEmpty() ->
                                    persistedDraftIds.add(id)
                                else -> {
                                    // H3: drop the mirror entry
                                    // only where saveDraft returned
                                    // true (durably stored) AND the
                                    // read-back verifies. Refused
                                    // entries stay for a later
                                    // signed-in launch.
                                    val saved = runCatching {
                                        sync.saveDraft(id, text)
                                    }.getOrDefault(false)
                                    val verified = saved &&
                                        runCatching {
                                            sync.draftFor(id)
                                        }.getOrDefault("") == text
                                    if (verified) {
                                        persistedDraftIds.add(id)
                                    } else {
                                        remaining[id] = text
                                    }
                                }
                            }
                        }
                        runCatching {
                            val editor = appContext
                                .getSharedPreferences(
                                    PREFS, Context.MODE_PRIVATE,
                                ).edit()
                            if (remaining.isEmpty()) {
                                editor.remove(KEY_DRAFTS)
                            } else {
                                val obj = JSONObject()
                                remaining.forEach { (id, text) ->
                                    obj.put(id, text)
                                }
                                editor.putString(KEY_DRAFTS, obj.toString())
                            }
                            editor.apply()
                        }
                    }
                }
            }
        }
        runCatching {
            val modes = JSONObject(prefs.getString(KEY_MODES, "{}") ?: "{}")
            modes.keys().forEach { id ->
                modes.optString(id).takeIf { it.isNotBlank() }
                    ?.let { modeBySession[id] = it }
            }
        }
        prefs.getStringSet(KEY_DELETED, emptySet())?.let {
            deletedSessionIds.addAll(it)
        }
        prefs.getStringSet(KEY_UI_ONLY, emptySet())?.let {
            uiOnlySessionIds.addAll(it)
        }
    }

    // Serialise + write off the main thread (whole-map JSON per
    // keystroke-debounce/send is ANR bait on the A07); a single
    // thread keeps queued writes in order. commit=true (delete
    // path) writes synchronously for durability, but every write
    // is sequence-stamped at snapshot time: a queued write whose
    // snapshot predates a newer one (e.g. the delete's commit) is
    // dropped instead of resurrecting the deleted draft/mode/
    // session row from its older whole-map snapshot.
    // persistLock + *Seq counters live in the companion (H1).
    private fun enqueuePersist(
        seq: AtomicLong,
        mySeq: Long,
        commit: Boolean,
        seqGuarded: Boolean = true,
        write: () -> Unit,
    ) {
        // Check + write under ONE lock hold: a write that started
        // before a newer snapshot was taken must not land after it
        // and revert prefs/workspace to the older whole-map state.
        // Single-id draft writes opt out (pass-5 M2): their
        // snapshot covers one chat, so a newer write for ANOTHER
        // chat must not drop them; saveDraft's deleted/foreign
        // refusal covers the delete/sign-out ordering instead.
        enqueuePersistTask(commit) {
            synchronized(persistLock) {
                if (!seqGuarded || mySeq == seq.get()) write()
            }
        }
    }

    /**
     * Run [task] on the ordered persist thread; commit=true waits
     * bounded on ONE latch (parity UI H5: the delete path batches
     * its snapshots into a single task instead of parking the main
     * thread on three sequential 2s waits).
     */
    private fun enqueuePersistTask(commit: Boolean, task: () -> Unit) {
        when {
            // Commit (delete path): run on the ordered persist
            // thread and wait bounded — durability without doing
            // whole-map IO inline on the main thread (M8). Ordering
            // vs queued writes is by seq + lock either way; a wait
            // timeout only delays the flush, never reorders it.
            commit && Thread.currentThread().name != "ui-persist" -> {
                val latch = CountDownLatch(1)
                persistScope.launch {
                    try {
                        task()
                    } finally {
                        latch.countDown()
                    }
                }
                runCatching { latch.await(2, TimeUnit.SECONDS) }
            }
            commit -> task()
            else -> persistScope.launch { runCatching { task() } }
        }
    }

    /** Mark a chat's draft locally changed (load-race guard, M5). */
    private fun noteDraftChanged(sessionId: String) {
        if (sessionId.isNotBlank()) {
            draftGenerations.merge(sessionId, 1L, Long::plus)
        }
    }

    /**
     * Write the composer-draft cache to the single workspace store
     * (ChatSync.saveDraft). Removed drafts clear their workspace
     * copy too (sent/cleared text must not resurrect), tracked via
     * [persistedDraftIds]. Sequence-guarded like the other persists
     * so a stale snapshot cannot overwrite a newer one. [commit]
     * runs inline for the delete path; workspace writes are file
     * writes, durable either way.
     */
    private fun persistDrafts(
        commit: Boolean = false,
        changedId: String? = null,
    ) {
        // Pass-5 M2: single-chat edits persist only that chat —
        // whole-map saveDraft per keystroke-debounce re-read every
        // workspace draft on the A07. Whole-map remains for
        // onPause/sign-out flushes (changedId == null).
        val (snapshot, mySeq) = synchronized(persistLock) {
            val snap = if (changedId != null) {
                composerDrafts[changedId]
                    ?.let { mapOf(changedId to it) }
                    ?: emptyMap()
            } else {
                composerDrafts.toMap()
            }
            snap to draftsSeq.incrementAndGet()
        }
        val appContext = applicationContext
        enqueuePersist(
            draftsSeq, mySeq, commit,
            seqGuarded = changedId == null,
        ) {
            val sync = ChatSync(appContext)
            val cleared = synchronized(persistLock) {
                if (changedId != null) {
                    if (changedId in persistedDraftIds &&
                        changedId !in snapshot
                    ) {
                        listOf(changedId)
                    } else {
                        emptyList()
                    }
                } else {
                    (persistedDraftIds - snapshot.keys).toList()
                }
            }
            cleared.forEach { id ->
                runCatching { sync.saveDraft(id, "") }
            }
            snapshot.forEach { (id, text) ->
                runCatching { sync.saveDraft(id, text) }
            }
            synchronized(persistLock) {
                // Merge, never replace: an id loadDraftAsync added
                // during these writes must survive, or its later
                // removal is never cleared from the workspace (M5).
                persistedDraftIds.removeAll(cleared.toSet())
                persistedDraftIds.addAll(snapshot.keys)
            }
        }
    }

    /** Load a chat's workspace draft into the cache/composer when
     *  the cache misses (synced draft, fresh process). */
    private fun loadDraftAsync(sessionId: String) {
        if (sessionId.isBlank() || composerDrafts.containsKey(sessionId)) return
        val generationAtStart = draftGenerations[sessionId] ?: 0L
        val appContext = applicationContext
        lifecycleScope.launch {
            val draft = withContext(Dispatchers.IO) {
                runCatching { ChatSync(appContext).draftFor(sessionId) }
                    .getOrDefault("")
            }
            if (draft.isEmpty() || isDestroyed) return@launch
            // Typed-and-cleared while the load was in flight: the
            // cache miss is genuine, do not resurrect the draft.
            if ((draftGenerations[sessionId] ?: 0L) != generationAtStart ||
                sessionId in deletedSessionIds
            ) {
                return@launch
            }
            synchronized(persistLock) { persistedDraftIds.add(sessionId) }
            if (!composerDrafts.containsKey(sessionId)) {
                composerDrafts[sessionId] = draft
            }
            if (sessionId == currentSessionId &&
                ::etComposer.isInitialized &&
                etComposer.text.isEmpty()
            ) {
                etComposer.setText(draft)
                etComposer.setSelection(draft.length)
            }
        }
    }

    private fun snapshotModes(): Pair<Map<String, String>, Long> =
        synchronized(persistLock) {
            modeBySession.toMap() to modesSeq.incrementAndGet()
        }

    private fun modesJson(snapshot: Map<String, String>): String {
        val obj = JSONObject()
        snapshot.forEach { (id, mode) -> obj.put(id, mode) }
        return obj.toString()
    }

    private fun persistModes(commit: Boolean = false) {
        val (snapshot, mySeq) = snapshotModes()
        enqueuePersist(modesSeq, mySeq, commit) {
            val editor = prefs.edit()
                .putString(KEY_MODES, modesJson(snapshot))
            if (commit) editor.commit() else editor.apply()
        }
    }

    private fun persistSessionSets(commit: Boolean = false) {
        // No silent cap eviction: every id here is an unfinished
        // delete; evicting one loses its launch retry and can
        // resurrect the chat. Retirement on definitive outcome
        // keeps the set small in practice.
        if (deletedSessionIds.size > MAX_DELETED_IDS) {
            Log.w(
                "MainActivity",
                "deleted-session set over cap: " +
                    deletedSessionIds.size,
            )
        }
        val (deleted, uiOnly, mySeq) = snapshotSessionSets()
        enqueuePersist(sessionSetsSeq, mySeq, commit) {
            val editor = prefs.edit()
                .putStringSet(KEY_DELETED, deleted)
                .putStringSet(KEY_UI_ONLY, uiOnly)
            if (commit) editor.commit() else editor.apply()
        }
    }

    private fun snapshotSessionSets(): Triple<Set<String>, Set<String>, Long> =
        synchronized(persistLock) {
            Triple(
                deletedSessionIds.toSet(),
                uiOnlySessionIds.toSet(),
                sessionSetsSeq.incrementAndGet(),
            )
        }

    /**
     * Delete-path durability in ONE sequenced persist task with a
     * single latch wait (parity UI H5). Each part still checks its
     * own sequence under the persist lock: a part superseded by a
     * newer snapshot is dropped (that newer write carries it),
     * the rest land in one editor commit — the tombstone set is
     * never lost because an unrelated modes snapshot moved on.
     */
    private fun persistDeleteState() {
        val (modes, modesMySeq) = snapshotModes()
        val (deleted, uiOnly, setsMySeq) = snapshotSessionSets()
        val (rows, sessionsMySeq) = snapshotSessions()
        enqueuePersistTask(commit = true) {
            synchronized(persistLock) {
                val editor = prefs.edit()
                var any = false
                if (modesMySeq == modesSeq.get()) {
                    editor.putString(KEY_MODES, modesJson(modes))
                    any = true
                }
                if (setsMySeq == sessionSetsSeq.get()) {
                    editor.putStringSet(KEY_DELETED, deleted)
                    editor.putStringSet(KEY_UI_ONLY, uiOnly)
                    any = true
                }
                if (sessionsMySeq == sessionsSeq.get()) {
                    editor.putString(
                        KEY_SESSIONS, sessionsJson(rows),
                    )
                    any = true
                }
                if (any) editor.commit()
            }
        }
    }

    private fun setupStartupServices() {
        // Wake Render in background; chat usable immediately.
        RenderWake.start()
        val wakeChip = TextView(this).apply {
            visibility = View.GONE
            // Status only: never intercept taps on the chat beneath.
            isClickable = false
            isFocusable = false
            textSize = 12f
            setPadding(28, 12, 28, 12)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 40f
                setColor(ContextCompat.getColor(this@MainActivity, R.color.surface))
            }
        }
        (findViewById<View>(android.R.id.content) as ViewGroup).addView(
            wakeChip,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply { topMargin = (56 * resources.displayMetrics.density).toInt() },
        )
        var hideChipJob: Job? = null
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                RenderWake.state.collect { state ->
                    val text = state.chipTextBn
                    wakeChip.text = text ?: ""
                    wakeChip.visibility =
                        if (text == null) View.GONE else View.VISIBLE
                    // Hide from a side job: delaying inside collect
                    // stalls every later state change behind it.
                    // Failed lingers a little longer than Ready so
                    // the "chat still works" note can be read, but
                    // must not sit over the chat forever.
                    hideChipJob?.cancel()
                    val hideAfterMs = when (state) {
                        is RenderWakeState.Ready -> 3_000L
                        is RenderWakeState.Failed -> 6_000L
                        else -> null
                    }
                    if (hideAfterMs != null) {
                        hideChipJob = launch {
                            delay(hideAfterMs)
                            if (RenderWake.state.value == state) {
                                wakeChip.visibility = View.GONE
                            }
                        }
                    }
                }
            }
        }
        // Account-scoping notices (quarantined/restored keys) reach
        // the user even outside sign-in / the Keys tab. Claim the
        // toast via consumeScopeNotice (auth-keys M1): KeysUi
        // claims it while that tab is open, so exactly one surface
        // toasts — no tab check needed here.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                val auth = WorkingPanel.auth(this@MainActivity)
                auth.scopeNoticeEvents.collect { notice ->
                    if (notice.isNotBlank() &&
                        auth.consumeScopeNotice(notice) &&
                        !isDestroyed
                    ) {
                        toast(notice)
                    }
                }
            }
        }
        // One-time-per-process startup work must not re-run on every
        // recreation (theme flip, font-scale change).
        if (!startupServicesDone) {
            startupServicesDone = true
            restoreSitePairingIfNeeded()
            PushTokenRegistrar.registerCurrentToken(this)
            val healthSnapshot = runCatching {
                com.farid.websitebuilder.health.HealthStore(this).load()
            }.getOrNull()
            HealthScheduler.schedule(this)
            // Stale snapshot (>6 h, or never checked): refresh the
            // keyless-lane verdicts now so auto-skip is current for
            // the first message, instead of waiting for the periodic
            // worker or the Health screen. Lanes only — probing the
            // user's keys stays with the worker/manual check. An
            // overlapping run returns alreadyRunning, never double-
            // probes; failure is silent (worker retries on schedule).
            if (healthSnapshot != null &&
                ApiHealthChecker.isStale(
                    healthSnapshot, System.currentTimeMillis(),
                )
            ) {
                lifecycleScope.launch {
                    try {
                        ApiHealthChecker(applicationContext).checkAll(
                            includeKeys = false,
                            includeLanes = true,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Silent: stored verdicts stay as they were.
                    }
                }
            }
            // No cold notification-permission ask at startup: it is
            // asked in context at the first background send / live
            // call, and from the settings dialog row.
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent, freshLaunch = true)
    }

    override fun onStart() {
        super.onStart()
        if (callActive) {
            timerHandler.removeCallbacks(timerTick)
            timerHandler.post(timerTick)
        }
        // Card tick stops itself while stopped; restart on return.
        startBrowserCardRefresh()
        // Browser controller may have been recreated while stopped.
        // Never re-register the OLD account's controller while a
        // rehost is in flight or the uid has moved on: agent
        // browse_* tools would drive the previous account's jar.
        browserFragment?.let { fragment ->
            fragment.controller?.let { registerBrowserController(it, fragment) }
        }
    }

    /**
     * Tell [Notifications] which chat is on screen (resumed + chat
     * tab), so a done/failed alert for that chat is suppressed
     * instead of buzzing over the result the user is watching.
     * Every other state publishes null: another tab, paused, or a
     * different chat finishing must still alert.
     */
    private fun publishForegroundChat() {
        Notifications.foregroundChatId =
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                currentTab == TAB_CHAT &&
                currentSessionId.isNotBlank()
            ) {
                currentSessionId
            } else {
                null
            }
    }

    override fun onResume() {
        super.onResume()
        AdManager.resume()
        // Auth may have completed while this instance was stopped /
        // a previous instance was destroyed: re-key the browser and
        // re-filter the drawer for the account now signed in.
        val uid = currentUid()
        if ((lastSeenUid != null && lastSeenUid != uid) ||
            uid != browserUid
        ) {
            if (lastSeenUid != null && lastSeenUid != uid) {
                clearAccountScopedUiState()
            }
            rehostBrowserIfUidChanged()
            refreshStoredSessionsAsync()
        }
        lastSeenUid = uid
        if (eventsMissedWhileStopped) {
            eventsMissedWhileStopped = false
            refreshStoredSessionsAsync()
            if (currentSessionId.isNotBlank()) {
                loadMessagesAsync(currentSessionId, scrollToBottom = false)
            }
            previewFragment?.refresh()
            refreshFilesFragment()
        }
        // Avatar/name may have changed elsewhere (panel, settings).
        if (::avatarHeader.isInitialized) refreshAvatars()
        if (::tvModel.isInitialized) refreshModelLabel()
        sideMenu?.refresh()
        // Returning from system app settings (permissions tab) or the
        // photo picker: re-read panel state instead of showing stale
        // permission/identity rows. A panel opened under another
        // account captured that uid's cookie vault: recreate it.
        if (workingPanel?.isShowing == true) {
            if (workingPanelUid != null && workingPanelUid != uid) {
                refreshPanelAfterAuthChange()
            } else {
                workingPanel?.refresh()
            }
        }
        checkKeyCountForHealth()
        // Idempotent with the onStart restart: guarantees the card
        // tick is running again even if it self-stopped pre-STARTED.
        startBrowserCardRefresh()
        publishForegroundChat()
        PrivacyLock.promptUnlockIfLocked(this)
    }

    /**
     * The manifest lists `uiMode` in configChanges, so flipping the
     * system light/dark theme does not recreate this activity — but
     * layouts and every programmatic colour (side menu, working
     * panel, call screen) were resolved once at inflation/creation
     * and would keep the old palette until process restart. Recreate
     * on a night-mode flip so values/values-night both apply live.
     * Session/composer state survives via prefs (onPause draft save).
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val newNight = newConfig.uiMode and
            Configuration.UI_MODE_NIGHT_MASK
        val nightFlipped =
            lastNightMode != Configuration.UI_MODE_NIGHT_UNDEFINED &&
                lastNightMode != newNight
        lastNightMode = newNight
        if (nightFlipped) {
            recreate()
            return
        }
        // Rotation does not recreate (manifest configChanges): bubble
        // widths were computed at bind time for the old orientation.
        if (::chatAdapter.isInitialized) chatAdapter.refreshWidths()
    }

    override fun onPause() {
        AdManager.pause()
        // No longer watching the chat: done/failed alerts post again.
        Notifications.foregroundChatId = null
        // Unsent composer text survives process death, bound to its
        // chat. The old single unbound slot is cleared so it can
        // never restore one chat's text into another.
        if (::etComposer.isInitialized) {
            stashComposerDraft()
            persistDrafts()
            Prefs.get(this).unsentDraft = ""
        }
        PrivacyLock.onAppPaused()
        super.onPause()
    }

    override fun onDestroy() {
        AdManager.destroy()
        // No dialog may outlive the activity (recreate leak).
        openDialogs.forEach { runCatching { it.dismiss() } }
        openDialogs.clear()
        runCatching { workingPanel?.dismiss() }
        registeredBrowserController?.let { Wiring.unregisterBrowser(it) }
        registeredBrowserController = null
        if (Wiring.confirmationHandler === confirmationHandler) {
            Wiring.confirmationHandler = null
        }
        if (Wiring.browserSurfaceHandler === browserSurfaceHandler) {
            Wiring.browserSurfaceHandler = null
        }
        timerHandler.removeCallbacks(timerTick)
        timerHandler.removeCallbacks(callStartWatchdog)
        browserCardHandler.removeCallbacks(browserCardTick)
        try {
            unregisterReceiver(eventReceiver)
        } catch (_: IllegalArgumentException) {
            // আগেই unregister হয়ে থাকলে কিছু করার নেই।
        }
        super.onDestroy()
    }

    // ------------------------------------------------------------------ চ্যাট

    private fun setupChat() {
        chatAdapter = ChatAdapter(onOption = { option, boundSessionId ->
            // The adapter may still show the previous chat during
            // the post-switch load window: its option answer must
            // never land in the newly opened chat.
            if (boundSessionId.isBlank() ||
                boundSessionId != currentSessionId ||
                boundSessionId != displayedSessionId
            ) {
                toast("The chat changed — please check the option again.")
                return@ChatAdapter
            }
            if (currentSessionId in localWorkingChatIds ||
                runningChatId == currentSessionId
            ) {
                // Never lose the tapped answer — and never destroy
                // unsent typed text to park it: append below it.
                val existing = etComposer.text.toString()
                val parked = when {
                    existing.isBlank() -> option
                    existing.trim() == option -> existing
                    else -> existing.trimEnd() + "\n" + option
                }
                etComposer.setText(parked)
                etComposer.setSelection(parked.length)
                composerDrafts[currentSessionId] = parked
                persistDrafts(changedId = currentSessionId)
                toast("Send after the current job finishes — your reply is kept in the composer.")
            } else {
                if (currentSessionId in approveEditsNextTurn) {
                    toast("Pre-approval is being used for this reply.")
                }
                sendUserText(option)
            }
        })
        // In-chat assistant avatar/header tap opens the working
        // panel (full activity detail; grouped Action history
        // cards render in the transcript itself). This was never
        // wired, so bubble avatars were dead taps.
        chatAdapter.onAvatarClick = { showWorkingPanel() }
        chatAdapter.onUndoCheckpoint = { checkpointId ->
            confirmRestoreCheckpoint(checkpointId)
        }
        rvChat.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        rvChat.adapter = chatAdapter
        setupActivityFeed()
    }

    private fun confirmRestoreCheckpoint(checkpointId: String) {
        val sessionId = currentSessionId
        if (sessionId.isBlank() || checkpointId.isBlank()) return
        AlertDialog.Builder(this)
            .setTitle("আগের অবস্থায় ফিরিয়ে আনবেন?")
            .setMessage(
                "এই উত্তরের আগের ফাইলগুলো পুনরুদ্ধার করা হবে। বর্তমান অবস্থা ব্যাকআপ স্ন্যাপশট হিসেবে সংরক্ষিত থাকবে।",
            )
            .setPositiveButton(R.string.restore) { _, _ ->
                appScope.launch {
                    val result = runCatching {
                        withContext(Dispatchers.IO) {
                            ProjectVersions.forSession(
                                applicationContext, sessionId,
                            ).restore(checkpointId, backupCurrent = true)
                        }
                    }
                    result.onSuccess { restored ->
                        previewFragment?.refresh()
                        refreshFilesFragment()
                        toast("Restored ${restored.fileCount} file(s).")
                    }.onFailure { err ->
                        toast(err.message ?: "Could not restore snapshot.")
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /**
     * Tool steps render in the transcript as grouped Action
     * history cards (one per turn); subagent slices and full
     * detail live in the is-working panel, opened by tapping
     * the header avatar, an assistant bubble header, or the
     * status line. The old pinned ActivityFeed auto-surfaced
     * every tool step over the chat (38% of the screen); the
     * feed refresh hook is kept as a no-op so event/session
     * call sites stay valid; restored slice state reaches the
     * panel through the restoredSlices hook in showWorkingPanel.
     */
    private fun setupActivityFeed() {
        refreshActivityFeed = { }
    }

    /** Auto-scroll only when already near the bottom: a streaming
     *  turn must not yank the list away from history being read. */
    private fun scrollChatToBottomIfNear() {
        val layoutManager = rvChat.layoutManager as? LinearLayoutManager
            ?: return
        val last = chatAdapter.itemCount - 1
        if (last < 0) return
        val lastVisible = layoutManager.findLastVisibleItemPosition()
        if (lastVisible >= last - 2) rvChat.scrollToPosition(last)
    }

    private fun appendItem(item: ChatItem, persist: Boolean = true) {
        // H2: displayed/bound change only when that session's items
        // are submitted. During the post-switch load window the
        // adapter still shows the previous chat; rebinding here made
        // its option buttons capture the NEW chat and send there.
        if (displayedSessionId.isBlank()) {
            displayedSessionId = currentSessionId
            if (::chatAdapter.isInitialized) {
                chatAdapter.boundSessionId = currentSessionId
            }
        }
        val wasNearBottom = run {
            val lm = rvChat.layoutManager as? LinearLayoutManager
            val lastVisible = lm?.findLastVisibleItemPosition() ?: -1
            lastVisible >= chatAdapter.itemCount - 3
        }
        val added = chatAdapter.add(item, currentSessionId)
        refreshEmptyState()
        if (wasNearBottom || item is ChatItem.Message &&
            item.role == ChatItem.Role.USER
        ) {
            rvChat.scrollToPosition(chatAdapter.itemCount - 1)
        }
        if (persist && added is ChatItem.Message) persistMessage(added)
    }

    private fun refreshEmptyState() {
        // Activity-only store (first turn running, no bubble yet)
        // is not an empty chat: the empty overlay must not cover
        // the working state.
        emptyChat.visibility = if (
            chatAdapter.isEmpty && !agentWorking
        ) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    /**
     * Send one user turn. With attachments, [attachmentPromptNote] is
     * appended to the text the agent receives (project-relative paths
     * of the copied files) while [attachmentDisplayNote] is the short
     * form shown in the user's bubble. Attachment-only sends (no typed
     * text) get a default English line so the turn is never blank.
     */
    private fun sendUserText(
        raw: String,
        attachmentPromptNote: String = "",
        attachmentDisplayNote: String = "",
        imageDataUrls: List<String> = emptyList(),
    ) {
        val text = raw.trim()
        if (text.isEmpty() && attachmentPromptNote.isEmpty()) return
        if (currentSessionId in localWorkingChatIds ||
            runningChatId == currentSessionId
        ) {
            // Option buttons bypass the composer's Stop state; a second
            // same-session send would overwrite the queued turn's stash
            // in App.pendingTurns and lose a message. Another chat
            // running does NOT block: the service queues this turn.
            toast("Send again after this chat's current job finishes.")
            return
        }
        // Sent text must never reappear as a draft after a kill.
        // (Option sends can leave unrelated composer text: keep it.)
        if (!::etComposer.isInitialized || etComposer.text.isBlank() ||
            etComposer.text.toString().trim() == text
        ) {
            composerDrafts.remove(currentSessionId)
            persistDrafts(changedId = currentSessionId)
        }
        Prefs.get(this).unsentDraft = ""

        val baseText = text.ifEmpty { "Please look at the attached file." }
        val displayText = baseText + attachmentDisplayNote
        val promptText = baseText + attachmentPromptNote
        // Re-send of a send that never reached the service: its
        // bubble is already in history — do not duplicate it. The
        // record expires: an identical genuine send later (after
        // other successful sends, or past the window) is new.
        val failed = failedSendTextBySession[currentSessionId]
        if (failed != null && failed.first == displayText &&
            System.currentTimeMillis() - failed.second <=
            FAILED_SEND_WINDOW_MS
        ) {
            failedSendTextBySession.remove(currentSessionId)
        } else {
            if (failed != null &&
                System.currentTimeMillis() - failed.second >
                FAILED_SEND_WINDOW_MS
            ) {
                failedSendTextBySession.remove(currentSessionId)
            }
            appendItem(
                ChatItem.Message(
                    id = UUID.randomUUID().toString(),
                    role = ChatItem.Role.USER,
                    text = displayText,
                )
            )
        }
        // প্রথম বার্তা দিয়ে সেশনের নাম হয়।
        sessions.firstOrNull { it.id == currentSessionId }?.let { session ->
            if (session.title == DEFAULT_SESSION_TITLE ||
                session.title == LEGACY_DEFAULT_SESSION_TITLE
            ) {
                session.title = baseText.take(40)
            }
            session.updatedAt = System.currentTimeMillis()
            saveSessions()
            sideMenu?.refresh()
            tvTitle.text = session.title
        }
        localWorkingChatIds.add(currentSessionId)
        localWorkingSinceMs[currentSessionId] =
            System.currentTimeMillis()
        clearThinkingFinished(currentSessionId)
        confirmationDeniedSessionIds.remove(currentSessionId)
        refreshWorkingUi()
        refreshActivityFeed?.invoke(false)
        watchLocalWorking(currentSessionId)
        // In-context notification ask: first background job, when
        // done/failed alerts actually matter to the user.
        NotificationPermission.maybeRequestOnce(
            this, notificationPermissionLauncher,
        )
        // AgentWorkService শুধু job_id/chat_id নেয়, payload নেয় না — তাই
        // লেখাটা আগে core/App-এর ব্রিজে জমা রাখি (broadcast-এর delivery
        // সার্ভিস শুরুর সঙ্গে race করতে পারে, সরাসরি stash পারে না)।
        // One send id for stash + broadcast twin: exact dedupe.
        val sendId = UUID.randomUUID().toString()
        val jobId = UUID.randomUUID().toString()
        // One-turn pre-approval (settings action): consumed by this
        // send, restored below if the send never reaches the service.
        val preAuthorizedEdits =
            approveEditsNextTurn.remove(currentSessionId)
        synchronized(retainedTurnLock) {
            // A retained turn from an earlier send that never ran
            // (watchdog-cleared / deferred) must not be polled by
            // this send's job ahead of the new text.
            retainedTurnBySession.remove(currentSessionId)?.let { old ->
                App.clearPendingTurn(
                    currentSessionId, old.promptText, old.sendId,
                )
            }
            retainedTurnBySession[currentSessionId] =
                RetainedTurn(
                    promptText, sendId, jobId, preAuthorizedEdits,
                )
            App.stashPendingTurn(
                currentSessionId, promptText, currentMode, sendId,
                preAuthorizedEdits, jobId = jobId,
                imageDataUrls = imageDataUrls,
            )
        }
        sendBroadcast(
            Intent(ACTION_SEND_MESSAGE)
                .setPackage(packageName)
                .putExtra(EXTRA_SESSION_ID, currentSessionId)
                .putExtra(EXTRA_TEXT, promptText)
                .putExtra(EXTRA_MODE, currentMode)
                .putExtra(App.EXTRA_SEND_ID, sendId)
                .putExtra(App.EXTRA_JOB_ID, jobId)
                .putExtra(App.EXTRA_PRE_AUTHORIZED_EDITS, preAuthorizedEdits)
        )
        val sent = startAgentService(
            Intent(ACTION_AGENT_START)
                .putExtra(EXTRA_JOB_ID, jobId)
                .putExtra(EXTRA_CHAT_ID, currentSessionId)
                .putExtra(EXTRA_LABEL, displayText.take(60))
                .putExtra(EXTRA_SESSION_ID, currentSessionId)
                .putExtra(EXTRA_TEXT, promptText)
                .putExtra(EXTRA_MODE, currentMode)
                .putExtra(App.EXTRA_SEND_ID, sendId)
                .putExtra(App.EXTRA_PRE_AUTHORIZED_EDITS, preAuthorizedEdits)
        )
        if (!sent) {
            // The persisted pending turn must not run later behind
            // the user's back (they were told to re-send). Cleared
            // off-main and only if still this text, so a fast
            // re-send's turn survives. The in-memory stash is
            // cleared too, so an edited re-send cannot run the
            // old text first.
            App.clearPendingTurn(currentSessionId, promptText, sendId)
            if (preAuthorizedEdits) {
                // The approved build never started: keep the
                // approval for the re-send the user was told to do.
                approveEditsNextTurn.add(currentSessionId)
            }
            val failedSession = currentSessionId
            synchronized(retainedTurnLock) {
                if (retainedTurnBySession[failedSession]?.sendId ==
                    sendId
                ) {
                    retainedTurnBySession.remove(failedSession)
                }
            }
            failedSendTextBySession[failedSession] =
                displayText to System.currentTimeMillis()
            val appContext = applicationContext
            appScope.launch {
                clearPersistedTurnIfStill(
                    appContext, failedSession, promptText, sendId,
                )
            }
            localWorkingChatIds.remove(currentSessionId)
            localWorkingSinceMs.remove(currentSessionId)
            markThinkingFinished(
                currentSessionId,
                failed = true,
                errorSummary =
                    "The assistant's background service hasn't started yet.",
            )
            refreshWorkingUi()
            appendItem(
                ChatItem.Message(
                    id = UUID.randomUUID().toString(),
                    role = ChatItem.Role.ERROR,
                    text = "The assistant's background service hasn't started yet — " +
                        "your message is kept in this chat; send it again once the service is up.",
                )
            )
        } else {
            // A send reached the service: any older failed-send
            // suppression for this chat is stale.
            failedSendTextBySession.remove(currentSessionId)
        }
    }

    /**
     * Clear the persisted pending turn only if no newer send for
     * the chat has replaced it. The retained-turn lock is held
     * across check+clear and across stash in [sendUserText], so a
     * fast identical re-send's persisted turn cannot be cleared
     * by the earlier send's async cleanup.
     */
    private fun clearPersistedTurnIfStill(
        context: Context,
        sessionId: String,
        promptText: String,
        sendId: String,
    ) {
        synchronized(retainedTurnLock) {
            val current = retainedTurnBySession[sessionId]
            if (current == null || current.sendId == sendId) {
                runCatching {
                    PendingTurnStore.clearIfMatches(
                        context, sessionId, promptText, sendId,
                    )
                }
            }
        }
    }

    /**
     * Queued cancel/delete: remove the retained turn from App's
     * in-memory pending queue AND the persisted copy, synchronously
     * for the persisted copy — the service job may be reached at
     * any moment, and the runner falls back to the persisted text
     * when the in-memory stash is gone. Returns true when a
     * retained turn was cleared.
     */
    private fun clearRetainedTurn(sessionId: String): Boolean {
        val retained = synchronized(retainedTurnLock) {
            retainedTurnBySession.remove(sessionId)
        } ?: return false
        App.clearPendingTurn(
            sessionId, retained.promptText, retained.sendId,
        )
        // Cancel/delete drops every stashed turn for the chat, not
        // just the retained one.
        App.clearPendingTurn(sessionId)
        runCatching {
            PendingTurnStore.clearIfMatches(
                applicationContext, sessionId, retained.promptText,
                retained.sendId,
            )
        }
        return true
    }

    /**
     * Stuck-state watchdog: promotion refusal / queue-full deferral /
     * interrupted jobs emit no done/error and an idle state with no
     * chat id, which used to leave the chat on Stop forever. If the
     * service is fully idle and this chat is still marked working
     * well after sending, the job is not coming — clear it. While
     * another chat runs, a queued turn is legitimate: keep waiting.
     */
    private fun watchLocalWorking(sessionId: String) {
        watchdogJobs.remove(sessionId)?.cancel()
        watchdogJobs[sessionId] = lifecycleScope.launch {
            while (sessionId in localWorkingChatIds &&
                runningChatId != sessionId
            ) {
                delay(12_000)
                if (sessionId !in localWorkingChatIds ||
                    runningChatId == sessionId || isDestroyed
                ) {
                    break
                }
                // Age from the actual send, not from this loop's
                // start: a re-armed watchdog must not clear early.
                val since = localWorkingSinceMs[sessionId] ?: break
                if (System.currentTimeMillis() - since < 12_000) {
                    continue
                }
                val serviceState = AgentWorkService.state.value
                if (sessionId in serviceState.queuedChatIds) {
                    // Legitimately queued behind the running turn:
                    // it will run on its own — keep waiting.
                    continue
                }
                if (sessionId in serviceState.deferredChatIds) {
                    // Deferred (BG-04): NOT queued — it only runs
                    // from its resume prompt. Keeping local-working
                    // forever pinned the chat on Stop with no way
                    // out. Clear local-working, keep the retained
                    // turn (resume tap still runs it; a re-send
                    // clears it first in sendUserText), and say so.
                    localWorkingChatIds.remove(sessionId)
                    localWorkingSinceMs.remove(sessionId)
                    if (retainedTurnBySession[sessionId]
                            ?.preAuthorizedEdits == true
                    ) {
                        approveEditsNextTurn.add(sessionId)
                    }
                    statusBySession[sessionId] =
                        "The job is waiting — run it from the notification, " +
                        "or send it again."
                    refreshWorkingUi()
                    if (sessionId == currentSessionId &&
                        lifecycle.currentState
                            .isAtLeast(Lifecycle.State.STARTED)
                    ) {
                        toast(statusBySession[sessionId].orEmpty())
                    }
                    break
                }
                if (!serviceState.running) {
                    // Idle does not prove the job is gone (deferred
                    // resume / promotion refusal): keep the retained
                    // turn so a resume tap can still run it, and say
                    // so instead of a flat "not started". A re-send
                    // clears the retained turn first (sendUserText),
                    // so the two cannot both run the old text.
                    localWorkingChatIds.remove(sessionId)
                    localWorkingSinceMs.remove(sessionId)
                    // The approved turn never ran: restore the
                    // approval for the re-send (L2).
                    if (retainedTurnBySession[sessionId]
                            ?.preAuthorizedEdits == true
                    ) {
                        approveEditsNextTurn.add(sessionId)
                    }
                    statusBySession[sessionId] =
                        "The job isn't running now — when the notification arrives, " +
                        "run it from there, or send it again."
                    refreshWorkingUi()
                    if (sessionId == currentSessionId &&
                        lifecycle.currentState
                            .isAtLeast(Lifecycle.State.STARTED)
                    ) {
                        toast(statusBySession[sessionId].orEmpty())
                    }
                    break
                }
            }
            watchdogJobs.remove(sessionId)
        }
    }

    /**
     * One AGENT_EVENT tool broadcast as a step. "cancelled" maps
     * to cancelled=true (⊘ Cancelled), never FAILED. Broadcasts
     * carry no timestamps; stamp first-seen/finish here (adapter
     * merge keeps the earliest start) so the panel shows real
     * elapsed/duration.
     */
    private fun toolStepFromIntent(
        intent: Intent,
    ): ChatItem.ToolStep {
        val (toolStatus, cancelled) =
            ActionHistoryRestore.parseBroadcastStatus(
                intent.getStringExtra(EXTRA_STATUS),
            )
        val nowMs = System.currentTimeMillis()
        return ChatItem.ToolStep(
            id = intent.getStringExtra(EXTRA_STEP_ID)
                ?: UUID.randomUUID().toString(),
            title = intent.getStringExtra(EXTRA_TITLE)
                ?: intent.getStringExtra(EXTRA_TEXT)
                ?: "Working…",
            detail = intent.getStringExtra(EXTRA_DETAIL).orEmpty(),
            status = toolStatus,
            toolName = intent
                .getStringExtra(EXTRA_TOOL_NAME).orEmpty(),
            argumentsSummary = intent
                .getStringExtra(EXTRA_ARGUMENTS).orEmpty(),
            resultSummary = intent
                .getStringExtra(EXTRA_RESULT).orEmpty(),
            diffSummary = intent
                .getStringExtra(EXTRA_DIFF).orEmpty(),
            errorSummary = intent
                .getStringExtra(EXTRA_ERROR).orEmpty(),
            startedAtMs = nowMs,
            finishedAtMs = if (
                toolStatus == ChatItem.ToolStatus.RUNNING
            ) {
                null
            } else {
                nowMs
            },
            cancelled = cancelled,
        )
    }

    /** Close still-RUNNING steps of the open chat + refresh its
     *  stash, so a later switch-back cannot resurrect a spinner. */
    private fun sweepRunningToolSteps() {
        if (!::chatAdapter.isInitialized) return
        chatAdapter.finishRunningToolSteps(
            System.currentTimeMillis(),
        )
        if (currentSessionId.isNotBlank()) {
            ActionHistoryRestore.stashSteps(
                toolStepsBySession,
                currentSessionId,
                chatAdapter.toolSteps(),
            )
        }
    }

    private fun onAgentEvent(intent: Intent) {
        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID)
        // A malformed broadcast with no session must not append to
        // or clear the open chat (L5).
        if (sessionId.isNullOrBlank()) return
        if (!sessionId.isNullOrBlank() && sessionId in deletedSessionIds) {
            // Deleted chat: never resurrect it in the UI. Its job
            // ending is the moment a tombstone held back by the
            // still-running job can retire — retry the delete.
            if (intent.getStringExtra(EXTRA_TYPE) in
                setOf("done", "error")
            ) {
                localWorkingChatIds.remove(sessionId)
                localWorkingSinceMs.remove(sessionId)
                retainedTurnBySession.remove(sessionId)
                appScope.launch { deleteChatEverywhere(sessionId) }
            }
            return
        }
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            // No UI mutation / toasts off-screen; reload on resume.
            eventsMissedWhileStopped = true
            if (intent.getStringExtra(EXTRA_TYPE) in setOf("done", "error")) {
                sessionId?.let {
                    localWorkingChatIds.remove(it)
                    localWorkingSinceMs.remove(it)
                }
            }
            return
        }
        if (!sessionId.isNullOrBlank() && sessionId != currentSessionId) {
            // অন্য সেশনের ঘটনা: বর্তমান চ্যাটে ঢোকাই না; অবস্থা শুধু
            // প্যাসিভ লেবেল, এই চ্যাটের Send/Stop বদলায় না।
            when (intent.getStringExtra(EXTRA_TYPE)) {
                "tool" -> {
                    // Stash the other chat's live steps so opening
                    // it mid-turn shows its Action history card;
                    // the persisted transcript rebuilds it after
                    // the turn (loadMessages) either way.
                    ActionHistoryRestore.stashSteps(
                        toolStepsBySession,
                        sessionId,
                        ActionHistoryRestore.mergeSteps(
                            toolStepsBySession[sessionId].orEmpty(),
                            listOf(toolStepFromIntent(intent)),
                        ),
                    )
                    if (!agentWorking) {
                        tvStatus.text = "Other chat busy"
                    }
                }
                "done", "error" -> {
                    localWorkingChatIds.remove(sessionId)
                    localWorkingSinceMs.remove(sessionId)
                    retainedTurnBySession.remove(sessionId)
                    cancelledQueuedSessionIds.remove(sessionId)
                    // Turn over: no stashed step may stay RUNNING.
                    toolStepsBySession[sessionId]?.let { stashed ->
                        ActionHistoryRestore.stashSteps(
                            toolStepsBySession,
                            sessionId,
                            ActionHistoryRestore.sweepRunning(
                                stashed,
                                System.currentTimeMillis(),
                            ),
                        )
                    }
                    refreshWorkingUi()
                }
                "user" -> {
                    // A new turn (live call) for that chat: a denial
                    // recorded for an earlier stopped turn must not
                    // poison it.
                    confirmationDeniedSessionIds.remove(sessionId)
                }
                else -> {
                    if (!agentWorking) tvStatus.text = "Other chat busy"
                }
            }
            return
        }
        when (intent.getStringExtra(EXTRA_TYPE)) {
            // লাইভ কলে বলা কথা (core/App-এর listener পাঠায়)।
            "user" -> {
                clearThinkingFinished(currentSessionId)
                confirmationDeniedSessionIds.remove(currentSessionId)
                val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                if (text.isNotBlank()) {
                    appendItem(
                        ChatItem.Message(
                            id = UUID.randomUUID().toString(),
                            role = ChatItem.Role.USER,
                            text = text,
                        )
                    )
                }
            }
            "assistant" -> {
                val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                val trains = intent.getBooleanExtra(EXTRA_TRAINS_ON_PROMPTS, false)
                val checkpointId = intent.getStringExtra(EXTRA_CHECKPOINT_ID)
                    ?.takeIf { it.isNotBlank() }
                // Blank text still shows when the training-lane label
                // must not be lost (chip-only bubble).
                if (text.isNotBlank() || trains) {
                    appendItem(
                        ChatItem.Message(
                            id = UUID.randomUUID().toString(),
                            role = ChatItem.Role.ASSISTANT,
                            text = text,
                            options = intent.getStringArrayExtra(EXTRA_OPTIONS)?.toList()
                                ?: emptyList(),
                            trainsOnPrompts = trains,
                            checkpointId = checkpointId,
                        )
                    )
                }
            }
            "tool" -> {
                val step = toolStepFromIntent(intent)
                val toolStatus = step.status
                chatAdapter.upsertToolStep(step, currentSessionId)
                if (toolStatus == ChatItem.ToolStatus.RUNNING &&
                    thinkingFinishedSessionId != currentSessionId
                ) {
                    // Thinking row (panel) follows the live tool;
                    // label capped, timer keeps the turn start.
                    chatAdapter.updateWorking(
                        sessionId = currentSessionId,
                        label = (
                            intent.getStringExtra(EXTRA_TITLE)
                                ?: intent.getStringExtra(EXTRA_TEXT)
                                ?: getString(R.string.agent_working)
                            ).take(80),
                        phase = ChatItem.ThinkingPhase.WORKING,
                        startedAtMs =
                            localWorkingSinceMs[currentSessionId],
                    )
                }
                refreshEmptyState()
                // Step is in the store: grouped Action history
                // card in chat + full detail in the panel.
                refreshActivityFeed?.invoke(true)
                scrollChatToBottomIfNear()
            }
            "error" -> {
                // The job of a queued turn the user cancelled was
                // reached and failed honestly (its pending text was
                // cleared): no error bubble for a deliberate cancel.
                if (currentSessionId in cancelledQueuedSessionIds &&
                    currentSessionId !in localWorkingChatIds
                ) {
                    // Consume the marker: leaving it swallowed a
                    // later genuine error for this chat (M2).
                    cancelledQueuedSessionIds.remove(currentSessionId)
                    sweepRunningToolSteps()
                    return
                }
                sweepRunningToolSteps()
                localWorkingChatIds.remove(currentSessionId)
                localWorkingSinceMs.remove(currentSessionId)
                retainedTurnBySession.remove(currentSessionId)
                statusBySession[currentSessionId] = "Something went wrong"
                markThinkingFinished(
                    currentSessionId,
                    failed = true,
                    errorSummary = intent.getStringExtra(EXTRA_TEXT)
                        ?: getString(R.string.error_generic),
                )
                refreshWorkingUi()
                appendItem(
                    ChatItem.Message(
                        id = UUID.randomUUID().toString(),
                        role = ChatItem.Role.ERROR,
                        text = intent.getStringExtra(EXTRA_TEXT)
                            ?: getString(R.string.error_generic),
                        // Prompt already went to that lane even though
                        // the turn failed — label stays honest.
                        trainsOnPrompts = intent.getBooleanExtra(
                            EXTRA_TRAINS_ON_PROMPTS, false,
                        ),
                    )
                )
                refreshActivityFeed?.invoke(true)
            }
            "done" -> {
                val wasCancelledQueued =
                    currentSessionId in cancelledQueuedSessionIds &&
                        currentSessionId !in localWorkingChatIds
                cancelledQueuedSessionIds.remove(currentSessionId)
                // Turn over: a step whose finish broadcast was
                // missed must not spin forever in the card.
                sweepRunningToolSteps()
                val doneCheckpointId = intent.getStringExtra(EXTRA_CHECKPOINT_ID)
                    ?.takeIf { it.isNotBlank() }
                if (doneCheckpointId != null && ::chatAdapter.isInitialized) {
                    chatAdapter.attachCheckpointToLatestAssistant(
                        doneCheckpointId, currentSessionId,
                    )?.let { updated -> persistMessage(updated) }
                }
                localWorkingChatIds.remove(currentSessionId)
                localWorkingSinceMs.remove(currentSessionId)
                retainedTurnBySession.remove(currentSessionId)
                markThinkingFinished(
                    currentSessionId,
                    cancelled = wasCancelledQueued,
                )
                statusBySession[currentSessionId] = if (wasCancelledQueued) {
                    "Queued job cancelled"
                } else {
                    getString(R.string.agent_done)
                }
                refreshWorkingUi()
                refreshActivityFeed?.invoke(true)
                previewFragment?.refresh()
                refreshFilesFragment()
            }
            "status" -> {
                val status = intent.getStringExtra(EXTRA_TEXT)
                    ?: intent.getStringExtra(EXTRA_STATUS)
                    ?: getString(R.string.agent_working)
                // Denial clearing is by service job id in the
                // collector (M10), not by matching status text.
                statusBySession[currentSessionId] = status
                // Status lines are the turn's real progress: feed
                // them into the thinking summary so the card's
                // THINKING PROCESS box is not empty live.
                if (::chatAdapter.isInitialized) {
                    chatAdapter.appendWorkingSummary(
                        currentSessionId, status,
                    )
                }
                refreshWorkingUi(serviceStatus = status)
            }
            else -> {
                // Unknown event types are ignored, never persisted as
                // system bubbles: a future type must not pollute
                // history permanently. Known types are whitelisted
                // above (user/assistant/tool/error/done/status).
            }
        }
    }

    /**
     * Single writer for Send/Stop + avatar dot + status, derived
     * per chat: Stop only when the OPEN chat runs; another chat
     * running is a passive label and Send stays usable (queueing).
     */
    private fun refreshWorkingUi(serviceStatus: String? = null) {
        // Running vs merely queued are different states: Stop is
        // only for the chat the service is actually running. A
        // queued chat shows its queue state; tapping cancels it
        // with a per-chat service STOP (chat_id honoured), so the
        // running chat and other queued jobs are untouched.
        val currentRunning = runningChatId == currentSessionId
        // Queued vs deferred from service state (BG-04): deferred
        // is not "Queued" — it waits for a resume tap, so the
        // composer stays Send and the label says how to run it.
        val serviceState = AgentWorkService.state.value
        val currentDeferred = !currentRunning &&
            currentSessionId in serviceState.deferredChatIds
        val currentQueued = !currentRunning && !currentDeferred &&
            (currentSessionId in localWorkingChatIds ||
                currentSessionId in serviceState.queuedChatIds)
        val otherRunning = (runningChatId != null &&
            runningChatId != currentSessionId) ||
            localWorkingChatIds.any { it != currentSessionId }
        // Composer button acts as Stop/cancel for running AND
        // queued; the click handler distinguishes them.
        val wasAgentWorking = agentWorking
        agentWorking = currentRunning || currentQueued
        // Browser card follows the agent: work starting restarts
        // its refresh (no-op if hidden/off-chat); work ending
        // repaints it neutral/paused at once and stops polling,
        // rather than leaving "Assistant is browsing" up. Only on
        // transition, so frequent status refreshes cannot keep
        // resetting the 1s tick.
        if (agentWorking != wasAgentWorking) {
            if (agentWorking) {
                startBrowserCardRefresh()
            } else {
                refreshBrowserCard()
                stopBrowserCardRefresh()
            }
        }
        if (::avatarHeader.isInitialized) {
            avatarHeader.isWorking =
                currentRunning || currentQueued || otherRunning
        }
        if (::btnSend.isInitialized) {
            when {
                currentRunning -> {
                    btnSend.setBackgroundResource(R.drawable.bg_circle_send_stop)
                    btnSend.setImageResource(R.drawable.ic_stop)
                    btnSend.setColorFilter(
                        ContextCompat.getColor(this, R.color.background),
                    )
                    btnSend.contentDescription = getString(R.string.stop)
                }
                currentQueued -> {
                    btnSend.setBackgroundResource(R.drawable.bg_pill_secondary)
                    btnSend.setImageResource(R.drawable.ic_stop)
                    btnSend.setColorFilter(
                        ContextCompat.getColor(this, R.color.text_primary),
                    )
                    btnSend.contentDescription = getString(R.string.queued)
                }
                else -> {
                    btnSend.setBackgroundResource(R.drawable.bg_circle_send_idle)
                    btnSend.setImageResource(R.drawable.ic_send)
                    btnSend.setColorFilter(android.graphics.Color.WHITE)
                    btnSend.contentDescription = getString(R.string.send)
                }
            }
        }
        if (::chatAdapter.isInitialized) {
            // In-chat working chip follows the open chat only;
            // another chat running must not mark this bubble.
            chatAdapter.setAssistantState(
                chatAdapter.assistantName,
                working = currentRunning || currentQueued,
                label = when {
                    currentRunning -> serviceStatus
                        ?.takeIf { it.isNotBlank() }
                        ?: getString(R.string.agent_working)
                    currentQueued -> "Queued"
                    else -> ""
                },
            )
            // Thinking row lifecycle: this sync is what creates /
            // updates / finishes the per-chat row the working
            // panel reads (liveThinking) — nothing else called
            // showWorking/hideWorking, so the panel's thinking
            // section was always empty. In the transcript the
            // step renders inside the grouped Action history
            // card; the avatar working chip + panel stay too.
            // Idempotent in the adapter, so calling it on every
            // refresh does not churn binds or move the timer.
            when {
                thinkingFinishedSessionId == currentSessionId ->
                    chatAdapter.hideWorking(
                        sessionId = currentSessionId,
                        failed = thinkingFinishedFailed,
                        cancelled = thinkingFinishedCancelled,
                        errorSummary = thinkingFinishedError,
                        keepRow = true,
                    )
                currentQueued -> chatAdapter.showWorking(
                    sessionId = currentSessionId,
                    label = "Queued…",
                    phase = ChatItem.ThinkingPhase.WAITING,
                    startedAtMs =
                        localWorkingSinceMs[currentSessionId],
                )
                currentRunning -> {
                    val row = chatAdapter.workingRow(currentSessionId)
                    val status = serviceStatus
                        ?.takeIf { it.isNotBlank() }
                    chatAdapter.showWorking(
                        sessionId = currentSessionId,
                        label = status
                            ?: row?.takeIf {
                                it.isRunning &&
                                    it.phase ==
                                    ChatItem.ThinkingPhase.WORKING
                            }?.label
                            ?: getString(R.string.agent_thinking),
                        phase = when {
                            status != null ->
                                ChatItem.ThinkingPhase.WORKING
                            else -> row?.takeIf { it.isRunning }?.phase
                                ?: ChatItem.ThinkingPhase.THINKING
                        },
                        startedAtMs =
                            localWorkingSinceMs[currentSessionId],
                    )
                }
                else -> chatAdapter.hideWorking(
                    sessionId = currentSessionId,
                    keepRow = true,
                )
            }
            if (::emptyChat.isInitialized) refreshEmptyState()
        }
        if (::tvStatus.isInitialized) {
            tvStatus.text = shortHeaderStatusLabel(
                when {
                    currentRunning -> serviceStatus
                        ?.takeIf { it.isNotBlank() }
                        ?: getString(R.string.agent_working)
                    currentQueued -> "Queued"
                    currentDeferred -> "Waiting to run"
                    otherRunning -> "Other chat busy"
                    else -> statusBySession[currentSessionId] ?: "Ready"
                },
            )
        }
    }

    // ------------------------------------------------------------------ ড্রয়ার / সেশন

    private fun setupDrawer() {
        findViewById<android.widget.ImageButton>(R.id.btnMenu).setOnClickListener {
            sideMenu?.refresh()
            drawer.openDrawer(Gravity.START)
        }
        // Rich side menu replaces the panel's old children (the old
        // btnNewChat/rvSessions list is gone after this, so nothing
        // wires or notifies a detached adapter any more).
        drawer.addDrawerListener(
            object : DrawerLayout.SimpleDrawerListener() {
                override fun onDrawerOpened(drawerView: android.view.View) {
                    sideMenu?.refresh()
                }

                override fun onDrawerClosed(drawerView: android.view.View) {
                    // Keyboard must not linger over the chat/drawer
                    // transition; composer focus goes with it.
                    hideComposerKeyboard()
                }
            }
        )
        sideMenu = SideMenu.installInto(
            findViewById(R.id.drawerPanel),
            SideMenuCallbacks(
                onOpenUsage = {
                    drawer.closeDrawer(Gravity.START)
                    UsageUi.show(this@MainActivity)
                },
                onOpenConnectors = {
                    drawer.closeDrawer(Gravity.START)
                    navigateToPage(TAB_CONNECTORS)
                },
                onOpenChat = { session ->
                    ensureUiSession(session)
                    selectSession(session.id, closeDrawer = true)
                    navigateToPage(TAB_CHAT)
                },
                onNewChat = { space -> newSession(space) },
                // Channels → WhatsApp: one-click pairing dialog
                // (server pairing code when available, honest wa.me
                // fallback until then — WhatsAppPairing.kt).
                onWhatsApp = {
                    drawer.closeDrawer(Gravity.START)
                    showWhatsAppPairingDialog(
                        this@MainActivity,
                        lifecycleScope,
                        onStateChanged = { sideMenu?.refresh() },
                    )
                },
                onSettings = {
                    drawer.closeDrawer(Gravity.START)
                    showSettingsDialog()
                },
                // Project → export ZIP / version snapshots /
                // deploy for the open chat (ProjectExportUi).
                onOpenProject = {
                    drawer.closeDrawer(Gravity.START)
                    showProjectExport()
                },
                // Feature dialogs (features/FeaturesUi): pinned
                // rows under Project, no extra tab.
                onOpenBroadcast = {
                    drawer.closeDrawer(Gravity.START)
                    FeaturesUi.showBroadcast(this@MainActivity)
                },
                onOpenNotes = {
                    drawer.closeDrawer(Gravity.START)
                    FeaturesUi.showNotes(this@MainActivity)
                },
                onOpenBackup = {
                    drawer.closeDrawer(Gravity.START)
                    showFeaturesBackup()
                },
                onOpenPrivacyLock = {
                    drawer.closeDrawer(Gravity.START)
                    trackDialog(
                        PrivacyLock.showSettingsDialog(this@MainActivity) {
                            showFeaturesBackup()
                        },
                    )
                },
                onOpenAccounts = {
                    drawer.closeDrawer(Gravity.START)
                    showFeaturesAccounts()
                },
                onOpenTheme = {
                    drawer.closeDrawer(Gravity.START)
                    showThemeDialog()
                },
                onDeleteChat = { session, onOutcome ->
                    deleteSession(session.id, onOutcome)
                },
            ),
            sessionsProvider = { providerSessions() },
            currentSessionIdProvider = { currentSessionId },
            // Honest Channels state: only the last server-confirmed
            // pairing record, never a locally guessed "connected".
            whatsAppStatusProvider = {
                when (WhatsAppPairingStore(this@MainActivity).load()) {
                    is WhatsAppPairingState.Connected ->
                        WhatsAppStatus.CONNECTED
                    is WhatsAppPairingState.ServerUnavailable ->
                        WhatsAppStatus.UNAVAILABLE
                    else -> WhatsAppStatus.NOT_CONNECTED
                }
            },
        )
    }

    /**
     * Old drawer-empty label is replaced by the side menu; every
     * sessions-changed call site now just refreshes the menu.
     */
    private fun refreshDrawerEmpty() {
        sideMenu?.refresh()
    }

    /**
     * Drawer/panel rows from immutable snapshots only (providers may
     * run on IO): owner-filtered store rows first, then UI chats the
     * store does not know yet; deleted ids never served, so an
     * in-flight refresh cannot resurrect a deleted chat in a list.
     */
    private fun providerSessions(): List<Session> {
        val storedIds = cachedStoredSessions.map { it.id }.toSet()
        val rows = (cachedStoredSessions + uiSessionSnapshot)
            .filter { it.id !in deletedSessionIds }
            .distinctBy { it.id }
        // Store rows (already owner-filtered by visibleSessions)
        // and ui-only chats created here serve directly; every
        // other UI row goes through filterVisibleByOwnerCache
        // (pass-5 M11: cache miss = foreign until a refresh
        // resolves it). OWNER_UNOWNED normalises to blank.
        val (direct, needsOwner) = rows.partition { session ->
            session.id in storedIds || session.id in uiOnlySessionIds
        }
        if (needsOwner.isEmpty()) return direct
        val ownerCache = HashMap<String, String>()
        needsOwner.forEach { session ->
            val owner = ownerHashBySession[session.id]
                ?: sessionOwnerCache[session.id]
            if (owner != null) {
                ownerCache[session.id] =
                    if (owner == OWNER_UNOWNED) "" else owner
            }
        }
        val filtered = runCatching {
            ChatSync(applicationContext)
                .filterVisibleByOwnerCache(needsOwner, ownerCache)
        }.getOrDefault(emptyList())
        return (direct + filtered)
            .sortedByDescending { it.updatedAtMs }
    }

    /** Make sure a SessionStore chat exists in the UI session list. */
    private fun ensureUiSession(session: Session) {
        if (session.id in deletedSessionIds) return
        val knownOwner = ownerHashBySession[session.id]
            ?: sessionOwnerCache[session.id].orEmpty()
        if (knownOwner.isNotBlank() && knownOwner != OWNER_UNOWNED) {
            val mine = runCatching {
                ChatSync(applicationContext).currentOwnerHash()
            }.getOrNull()
            if (knownOwner != mine) return
        }
        // Parity UI H4: strip the ui-only marker only once
        // ownership is recorded somewhere selectSession accepts;
        // stripping it for an unresolved row made the very next
        // select refuse a chat the caller had just verified.
        val ownerRecorded = session.id in ownerHashBySession ||
            sessionOwnerCache.containsKey(session.id) ||
            cachedStoredSessions.any { it.id == session.id }
        if (ownerRecorded) uiOnlySessionIds.remove(session.id)
        if (sessions.none { it.id == session.id }) {
            sessions.add(
                0,
                UiSession(
                    id = session.id,
                    title = normalizeSessionTitle(session.title),
                    updatedAt = session.updatedAtMs,
                ),
            )
            saveSessions()
        }
    }

    /**
     * Side-menu Project row: share/save ZIP, version snapshots
     * (save/restore/delete) and deploy for the open chat's
     * project (ui/ProjectExport.kt). Restore/delete confirm
     * inside those dialogs; a restore refreshes preview + files.
     */
    private fun showProjectExport() {
        val sessionId = currentSessionId
        if (sessionId.isBlank()) {
            toast("Open a chat first.")
            return
        }
        val title = sessions.firstOrNull { it.id == sessionId }
            ?.title?.takeIf { it.isNotBlank() } ?: "Project"
        ProjectExportUi.show(
            activity = this,
            sessionId = sessionId,
            projectName = title,
            onProjectRestored = {
                previewFragment?.refresh()
                filesFragment()?.refresh()
            },
        )
    }

    /** Encrypted backup dialog with this activity's SAF launchers. */
    private fun showFeaturesBackup() {
        FeaturesUi.showBackup(
            this,
            launchCreateDocument = { fileName ->
                launchBackupCreate(fileName)
            },
            launchOpenDocument = { launchBackupOpen() },
        )
    }

    /**
     * Accounts dialog: one-tap switching for isolated AI provider WebView
     * profiles, plus manual sign-out / account-picker flow for the app's own
     * Google identity — never automatic rotation.
     */
    private fun showFeaturesAccounts() {
        FeaturesUi.showAccounts(
            this,
            onSignOut = { startSignOut() },
            onSignIn = { startSignIn() },
            onOpenSession = { session -> openProviderBrowserSession(session) },
            onDeleteSessionProfile = { session -> deleteProviderBrowserProfile(session) },
            activeBrowserSessionId = browserSessionId,
        )
    }

    /**
     * One-tap switch to a provider account's isolated WebView profile and
     * preset URL. Rehosts BrowserFragment without wiping other profiles or
     * PreviewFragment storage.
     */
    private fun openProviderBrowserSession(session: AccountSession) {
        if (browserSessionId == session.id && browserFragment != null) {
            navigateToPage(TAB_BROWSER)
            return
        }
        val profileName = MultiAccountPresets.profileNameFor(session)
        val vaultUid = MultiAccountPresets.vaultUidForProfile(profileName)
        val startUrl = MultiAccountPresets.startUrlFor(session.provider)
        val ownerUid = currentUid()
        browserSessionId = session.id
        browserProfileName = profileName
        browserProfileOwnerUid = ownerUid
        browserUid = vaultUid
        browserRehostInFlight = true
        val generation = ++browserRehostGeneration
        registeredBrowserController?.let { Wiring.unregisterBrowser(it) }
        registeredBrowserController = null
        navigateToPage(TAB_BROWSER)
        appScope.launch {
            browserRehostMutex.withLock {
                val oldFragment = browserFragment
                if (oldFragment != null) {
                    runCatching { oldFragment.prepareForAccountSwitch() }
                }
                withContext(Dispatchers.Main) {
                    if (generation == browserRehostGeneration) {
                        browserRehostInFlight = false
                    }
                    if (isDestroyed ||
                        generation != browserRehostGeneration ||
                        browserUid != vaultUid
                    ) {
                        return@withContext
                    }
                    val fragment = BrowserFragment.newInstance(
                        uid = vaultUid,
                        startUrl = startUrl,
                        profileName = profileName,
                        accountLabel = session.label,
                        providerName = session.provider,
                    )
                    fragment.onSwitchAccountsRequested = { showFeaturesAccounts() }
                    browserFragment = fragment
                    hostedTabs.add(TAB_BROWSER)
                    findViewById<View>(R.id.tvBrowserPlaceholder).visibility =
                        View.GONE
                    supportFragmentManager.beginTransaction()
                        .replace(R.id.containerBrowser, fragment)
                        .commitNowAllowingStateLoss()
                    observeBrowserController(fragment)
                    fragment.controller?.let {
                        registerBrowserController(it, fragment)
                    }
                    fragment.setBrowserVisible(currentTab == TAB_BROWSER)
                }
            }
        }
    }

    /**
     * Deletes a provider session's isolated WebView profile data and its
     * per-profile encrypted cookie vault. If that profile is currently open,
     * rehosts the Browser tab back to the default app uid first so Chromium
     * permits profile deletion cleanly.
     */
    private fun deleteProviderBrowserProfile(session: AccountSession) {
        val profileName = MultiAccountPresets.profileNameFor(session)
        val vaultUid = MultiAccountPresets.vaultUidForProfile(profileName)
        val appContext = applicationContext
        val wasOpen = browserSessionId == session.id || browserProfileName == profileName
        if (wasOpen) {
            browserSessionId = null
            browserProfileName = null
            browserProfileOwnerUid = null
            val fallbackUid = currentUid()
            browserUid = fallbackUid
            browserRehostInFlight = true
            val generation = ++browserRehostGeneration
            registeredBrowserController?.let { Wiring.unregisterBrowser(it) }
            registeredBrowserController = null
            appScope.launch {
                browserRehostMutex.withLock {
                    val oldFragment = browserFragment
                    if (oldFragment != null) {
                        runCatching { oldFragment.prepareForAccountSwitch() }
                    }
                    withContext(Dispatchers.Main) {
                        if (generation == browserRehostGeneration) {
                            browserRehostInFlight = false
                        }
                        if (!isDestroyed &&
                            generation == browserRehostGeneration &&
                            oldFragment != null
                        ) {
                            val replacement = BrowserFragment.newInstance(uid = fallbackUid)
                            replacement.onSwitchAccountsRequested = { showFeaturesAccounts() }
                            browserFragment = replacement
                            hostedTabs.add(TAB_BROWSER)
                            supportFragmentManager.beginTransaction()
                                .replace(R.id.containerBrowser, replacement)
                                .commitNowAllowingStateLoss()
                            observeBrowserController(replacement)
                            replacement.controller?.let {
                                registerBrowserController(it, replacement)
                            }
                            replacement.setBrowserVisible(currentTab == TAB_BROWSER)
                        }
                        runCatching { WebViewProfiles.deleteProfile(profileName) }
                    }
                    withContext(Dispatchers.IO) {
                        runCatching {
                            val isolated = WebViewProfiles.isIsolatedProfile(profileName)
                            CookieVault(
                                appContext,
                                vaultUid,
                                if (isolated) profileName else null,
                            ).clear()
                        }
                    }
                }
            }
        } else {
            appScope.launch(Dispatchers.IO) {
                runCatching {
                    val isolated = WebViewProfiles.isIsolatedProfile(profileName)
                    CookieVault(
                        appContext,
                        vaultUid,
                        if (isolated) profileName else null,
                    ).clear()
                }
                withContext(Dispatchers.Main) {
                    runCatching { WebViewProfiles.deleteProfile(profileName) }
                }
            }
        }
    }

    private fun launchBackupCreate(fileName: String) {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_TITLE, fileName)
        }
        backupCreateLauncher.launch(intent)
    }

    private fun launchBackupOpen() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        backupOpenLauncher.launch(intent)
    }

    @Deprecated("ProjectExportUi Save-ZIP picker result")
    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: android.content.Intent?,
    ) {
        if (ProjectExportUi.handleActivityResult(
                this, requestCode, resultCode, data,
            )
        ) {
            return
        }
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
    }

    /**
     * Side-menu settings gear. There is no standalone settings screen,
     * so the gear must not silently land on the Keys tab (it did):
     * offer every real settings surface and route to it.
     */
    private fun showSettingsDialog() {
        trackDialog(
            SettingsDialogUi.show(
                this,
                SettingsActions(
                    preApproveEditsOn = currentSessionId in approveEditsNextTurn,
                    privacyLockEnabled = PrivacyLock.isEnabled(this),
                    onApiKeys = { navigateToPage(TAB_KEYS) },
                    onConnectors = { navigateToPage(TAB_CONNECTORS) },
                    onAssistantPicture = { avatarPicker.showDialog() },
                    onAssistantIdentity = { showWorkingPanel(WorkingTab.IDENTITY) },
                    onPermissions = { showWorkingPanel(WorkingTab.PERMISSIONS) },
                    onFreeModelLanes = { showFreeLanesDialog() },
                    onApiHealthCheck = {
                        runCatching {
                            HealthUi.showDialog(supportFragmentManager)
                        }.onFailure { toast("Couldn't open the health check") }
                    },
                    onTheme = { showThemeDialog() },
                    onNotifications = {
                        val shown = NotificationPermission.requestForSettings(
                            this,
                            notificationPermissionLauncher,
                        )
                        if (!shown) {
                            toast("Notification permission is already on.")
                        }
                    },
                    onAppSettings = {
                        runCatching {
                            startActivity(
                                Intent(
                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.fromParts("package", packageName, null),
                                ),
                            )
                        }.onFailure { toast("Couldn't open Settings") }
                    },
                    onAdPrivacy = { AdManager.showPrivacyOptions(this) },
                    onTogglePreApproveEdits = { toggleApproveEdits() },
                    onBroadcast = { FeaturesUi.showBroadcast(this) },
                    onNotes = { FeaturesUi.showNotes(this) },
                    onPrivacyLock = {
                        trackDialog(
                            PrivacyLock.showSettingsDialog(this) {
                                showFeaturesBackup()
                            },
                        )
                    },
                    onBackup = { showFeaturesBackup() },
                    onAccounts = { showFeaturesAccounts() },
                ),
            ),
        )
    }

    /**
     * Approve-edits action: pre-authorise project file edits/writes
     * for the NEXT send in the open chat only, so a background build
     * does not stall on a confirmation card nobody sees. Only
     * delete/destructive still asks (engine policy, Bengali
     * card); everything else never cards.
     */
    private fun toggleApproveEdits() {
        val sessionId = currentSessionId
        if (sessionId.isBlank()) {
            toast("Open a chat first.")
            return
        }
        if (approveEditsNextTurn.remove(sessionId)) {
            App.disarmLivePreAuthorizedEdits(sessionId)
            toast("Pre-approval turned off.")
        } else {
            approveEditsNextTurn.add(sessionId)
            // Arm the next live-call turn for this chat too (M4).
            App.armLivePreAuthorizedEdits(sessionId)
            toast(
                "File edits pre-approved for the next message — " +
                    "only deletes/destructive actions will still " +
                    "ask (Bengali card); sensitive files are " +
                    "refused outright, never carded.",
            )
        }
    }

    /** Header model label: pinned model title, or Auto (default). */
    private fun refreshModelLabel() {
        val prefs = Prefs.get(this)
        val label = ModelCatalog.headerLabel(
            prefs.pinnedModelProvider,
            prefs.pinnedModelId,
        )
        tvModel.text = "$label ▾"
        tvModel.contentDescription =
            "Model: $label. Tap to choose a model"
    }

    /**
     * 1-tap Preview Fix host hook: jump to the chat tab and send
     * the fragment's untrusted-wrapped error prompt as a normal
     * user turn (sendUserText guards busy/queue exactly like a
     * typed send).
     */
    private fun wirePreviewFix(fragment: PreviewFragment) {
        fragment.onFixRequested = { prompt ->
            navigateToPage(TAB_CHAT)
            sendUserText(prompt)
        }
        fragment.onExportRequested = {
            showProjectExport()
        }
    }

    /**
     * Header model selector: Auto (default) plus every available
     * model — free lanes, own-key Gemini/Groq/OpenRouter and the
     * live-call models (net/ModelCatalog). Picking one pins it as
     * the routing preference (Prefs); the Router tries it first
     * and still falls back, so a dead/parked pin never strands a
     * turn. A live pin orders live calls only; chat stays Auto.
     */
    private fun showModelSelector() {
        val prefs = Prefs.get(this)
        val choices = ModelCatalog.choices()
        var rows = buildModelSelectorRows(
            choices, "",
            prefs.pinnedModelProvider, prefs.pinnedModelId,
        )

        val note = TextView(this).apply {
            // Truthful routing note (ModelCatalog.SELECTOR_NOTE):
            // coding/planning start on own keys but a free pin
            // leads there too and tool-capable free lanes are
            // the fallback; server lanes are live via /api/free (sign-in).
            text = ModelCatalog.SELECTOR_NOTE
            textSize = 13f
            setTextColor(
                ContextCompat.getColor(
                    this@MainActivity, R.color.text_secondary,
                ),
            )
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        val search = EditText(this).apply {
            hint = "Search models… (e.g. Gemini, Hydrogen, free)"
            textSize = 14f
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            contentDescription = "Search models"
            setPadding(dp(20), dp(10), dp(20), dp(10))
        }
        val empty = TextView(this).apply {
            text = "No model matches that search."
            textSize = 14f
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(20), dp(16), dp(20), dp(16))
            setTextColor(
                ContextCompat.getColor(
                    this@MainActivity, R.color.text_secondary,
                ),
            )
        }
        lateinit var dialog: AlertDialog
        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = rows.size
            override fun getItem(position: Int): ModelSelectorRow =
                rows[position]
            override fun getItemId(position: Int): Long =
                position.toLong()
            override fun getViewTypeCount(): Int = 2
            override fun getItemViewType(position: Int): Int =
                if (rows[position].choice == null) 0 else 1
            override fun areAllItemsEnabled(): Boolean = false
            override fun isEnabled(position: Int): Boolean =
                rows[position].choice != null

            override fun getView(
                position: Int,
                convertView: View?,
                parent: ViewGroup,
            ): View {
                val row = rows[position]
                val section = row.section
                if (section != null) {
                    val header = (convertView as? TextView)
                        ?: TextView(this@MainActivity)
                    header.text = section
                    header.textSize = 12f
                    header.setTypeface(
                        header.typeface, android.graphics.Typeface.BOLD,
                    )
                    header.setTextColor(
                        ContextCompat.getColor(
                            this@MainActivity, R.color.primary,
                        ),
                    )
                    header.setBackgroundColor(
                        ContextCompat.getColor(
                            this@MainActivity,
                            R.color.surface_container,
                        ),
                    )
                    header.setPadding(
                        dp(20), dp(8), dp(20), dp(8),
                    )
                    header.contentDescription = section
                    return header
                }
                val choice = row.choice!!
                val root = (convertView as? LinearLayout)
                    ?: LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = dp(56)
                        setPadding(dp(16), dp(8), dp(20), dp(8))
                        val check = TextView(this@MainActivity).apply {
                            textSize = 16f
                            gravity = Gravity.CENTER
                            layoutParams = LinearLayout.LayoutParams(
                                dp(32),
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            )
                        }
                        val column = LinearLayout(this@MainActivity)
                            .apply {
                                orientation = LinearLayout.VERTICAL
                                layoutParams =
                                    LinearLayout.LayoutParams(
                                        0,
                                        ViewGroup.LayoutParams
                                            .WRAP_CONTENT,
                                        1f,
                                    )
                                addView(
                                    TextView(this@MainActivity)
                                        .apply { textSize = 15f },
                                )
                                addView(
                                    TextView(this@MainActivity)
                                        .apply { textSize = 12f },
                                )
                            }
                        addView(check)
                        addView(column)
                    }
                val check = root.getChildAt(0) as TextView
                val column = root.getChildAt(1) as LinearLayout
                val title = column.getChildAt(0) as TextView
                val detail = column.getChildAt(1) as TextView
                check.text = if (row.selected) "✓" else ""
                check.setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity, R.color.success,
                    ),
                )
                title.text = choice.title
                title.setTypeface(
                    title.typeface,
                    if (row.selected) {
                        android.graphics.Typeface.BOLD
                    } else {
                        android.graphics.Typeface.NORMAL
                    },
                )
                title.setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity, R.color.text_primary,
                    ),
                )
                val modelId = choice.ref?.model
                    ?.takeIf { it.isNotBlank() }
                detail.text = listOfNotNull(
                    choice.detail.takeIf { it.isNotBlank() },
                    modelId?.takeIf { it != choice.title },
                ).joinToString(" · ")
                detail.setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity, R.color.text_secondary,
                    ),
                )
                root.contentDescription = buildString {
                    append(choice.title)
                    if (detail.text.isNotBlank()) {
                        append(", ").append(detail.text)
                    }
                    if (row.selected) append(", selected")
                }
                return root
            }
        }
        val list = ListView(this).apply {
            this.adapter = adapter
            divider = null
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.52f)
                    .toInt(),
            )
            setOnItemClickListener { _, _, position, _ ->
                val choice = rows.getOrNull(position)?.choice
                    ?: return@setOnItemClickListener
                prefs.setPinnedModel(
                    choice.ref?.providerId,
                    choice.ref?.model,
                )
                refreshModelLabel()
                dialog.dismiss()
                toast(
                    when (choice.kind) {
                        ModelChoiceKind.AUTO ->
                            "Model: Auto — best available " +
                                "for each message."
                        ModelChoiceKind.LIVE ->
                            "Live-call model pinned: " +
                                "${choice.title}. Chat stays " +
                                "on Auto."
                        else ->
                            "Model pinned: ${choice.title}. " +
                                "It is tried first, with Auto " +
                                "fallback if it fails."
                    },
                )
            }
        }
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(
                s: CharSequence?, start: Int, count: Int, after: Int,
            ) = Unit
            override fun onTextChanged(
                s: CharSequence?, start: Int, before: Int, count: Int,
            ) = Unit
            override fun afterTextChanged(s: Editable?) {
                rows = buildModelSelectorRows(
                    choices, s?.toString().orEmpty(),
                    prefs.pinnedModelProvider, prefs.pinnedModelId,
                )
                adapter.notifyDataSetChanged()
                empty.visibility = if (
                    rows.none { it.choice != null }
                ) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
                list.setSelection(0)
            }
        })
        // Strong-model pin quick row: one tap pins own-key
        // Hydrogen (tried first on every turn, Auto fallback
        // behind it); Auto clears the pin. Hidden only if
        // Hydrogen ever leaves the own-key catalog.
        val strongRef = ModelCatalog.strongPinRef()
        val quickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(4), dp(16), dp(4))
            visibility = if (strongRef == null) {
                View.GONE
            } else {
                View.VISIBLE
            }
        }
        if (strongRef != null) {
            val strongPinned = ModelCatalog.isStrongPinned(
                prefs.pinnedModelProvider, prefs.pinnedModelId,
            )
            val autoPinned = prefs.pinnedModelProvider.isBlank()
            fun quickButton(
                label: String,
                selected: Boolean,
                onTap: () -> Unit,
            ): android.widget.Button =
                android.widget.Button(this).apply {
                    text = if (selected) "✓ $label" else label
                    textSize = 13f
                    minHeight = dp(48)
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        1f,
                    )
                    setOnClickListener { onTap() }
                }
            quickRow.addView(
                quickButton(
                    "★ Hydrogen pin", strongPinned,
                ) {
                    prefs.setPinnedModel(
                        strongRef.providerId, strongRef.model,
                    )
                    refreshModelLabel()
                    dialog.dismiss()
                    toast(
                        "Strong model pinned: Hydrogen is " +
                            "tried first on every message, " +
                            "with Auto fallback if it fails.",
                    )
                },
            )
            quickRow.addView(
                quickButton("Auto", autoPinned) {
                    prefs.setPinnedModel(null, null)
                    refreshModelLabel()
                    dialog.dismiss()
                    toast(
                        "Model: Auto — best available " +
                            "for each message.",
                    )
                },
            )
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(note)
            addView(quickRow)
            addView(search)
            addView(empty)
            addView(list)
        }
        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.select_model)
            .setView(container)
            .setNegativeButton(R.string.cancel, null)
            .show()
        trackDialog(dialog)
        // Open scrolled to the pinned model, not always at Auto.
        val selectedIndex = rows.indexOfFirst { it.selected }
        if (selectedIndex > 0) {
            list.post { list.setSelection(selectedIndex) }
        }
    }

    /**
     * Free-lane opt-in for signed-in users with their own keys
     * (Prefs.freeLanesEnabled had readers but no writer, so it was
     * permanently off). Off is not own-keys-only in absolute
     * terms: with no usable own key the keyless lanes still run
     * as fallback (App.freeLanePolicy) — the labels say so.
     */
    private fun showFreeLanesDialog() {
        val prefs = Prefs.get(this)
        val labels = arrayOf(
            FREE_LANES_OFF_LABEL,
            FREE_LANES_ON_LABEL,
        )
        trackDialog(
            AlertDialog.Builder(this)
                .setTitle("Free model lanes")
                .setSingleChoiceItems(
                    labels,
                    if (prefs.freeLanesEnabled) 1 else 0,
                ) { dialog, which ->
                    prefs.freeLanesEnabled = which == 1
                    dialog.dismiss()
                    toast(
                        if (which == 1) {
                            FREE_LANES_ON_TOAST
                        } else {
                            FREE_LANES_OFF_TOAST
                        }
                    )
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        )
    }

    /** Track a shown dialog so onDestroy can dismiss it. */
    private fun trackDialog(dialog: AlertDialog): AlertDialog {
        openDialogs.add(dialog)
        dialog.setOnDismissListener { openDialogs.remove(dialog) }
        return dialog
    }

    /**
     * Show one Bengali confirmation dialog and suspend for the
     * answer. Only while RESUMED: a turn running in the background
     * service with the app not in front is denied at once (the
     * model relays that approval in the app is needed) rather
     * than a dialog appearing over another app or the action
     * proceeding unseen. Dismiss/cancel/destroy/timeout (engine
     * cancels this coroutine) all deny.
     */
    private suspend fun confirmToolAction(
        request: ToolConfirmationRequest,
    ): ConfirmationOutcome {
        // Bound to its chat: a deleted/stopped chat's tool never
        // gets a dialog, however long it queued behind another.
        // The user stopped/deleted it: that is a decline.
        if (request.sessionId in deletedSessionIds ||
            request.sessionId in confirmationDeniedSessionIds
        ) {
            return ConfirmationOutcome.DECLINED
        }
        // Not RESUMED: nobody can answer — UNAVAILABLE, not a
        // decline the model would read as the user's refusal.
        if (isFinishing || isDestroyed ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        ) {
            return ConfirmationOutcome.UNAVAILABLE
        }
        return withContext(Dispatchers.Main) {
            // Re-check on the main thread: the activity may have
            // left the foreground while this was queued.
            if (request.sessionId in deletedSessionIds ||
                request.sessionId in confirmationDeniedSessionIds
            ) {
                return@withContext ConfirmationOutcome.DECLINED
            }
            if (isFinishing || isDestroyed ||
                !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            ) {
                return@withContext ConfirmationOutcome.UNAVAILABLE
            }
            suspendCancellableCoroutine { cont ->
                val chatTitle = sessions
                    .firstOrNull { it.id == request.sessionId }?.title
                    ?: cachedStoredSessions
                        .firstOrNull { it.id == request.sessionId }?.title
                    ?: "Another chat"
                // Owner order: this card only ever shows for
                // delete/destructive tools, and it is in Bengali.
                val isDelete = request.toolName in setOf(
                    "delete_file", "delete_dir",
                )
                val isMoveOverwrite = request.toolName == "move_file"
                val isCancelReminder =
                    request.toolName == "cancel_reminder"
                val isImportOverwrite =
                    request.toolName == "github_import"
                val isScreenshotOverwrite =
                    request.toolName == "browse_screenshot"
                val message = buildString {
                    append("চ্যাট: ")
                    append(chatTitle)
                    append("\n\n")
                    append(request.detail.ifBlank { request.summary })
                    if (request.spoken) {
                        append("\n\n(লাইভ কল থেকে নির্দেশ)")
                    }
                    append(
                        "\n\nনা বললে এটি করা হবে না।",
                    )
                }
                // MCP merge/deploy/SQL/payment is not a delete:
                // generic Bengali approval wording for those
                // (detected from tool name + detail), exact
                // delete wording only for real deletes.
                val mcpTitle = McpApprovalLabels.title(
                    request.toolName, request.detail,
                )
                val dialog = AlertDialog.Builder(this@MainActivity)
                    .setTitle(
                        when {
                            mcpTitle != null -> mcpTitle
                            isDelete -> "ডিলিট করবেন?"
                            isMoveOverwrite ->
                                "আগের ফাইলটি ডিলিট করে বদলে দেবেন?"
                            isCancelReminder ->
                                "রিমাইন্ডার বাতিল করবেন?"
                            isImportOverwrite ->
                                "আগের ফাইল ডিলিট করে ইমপোর্ট করবেন?"
                            isScreenshotOverwrite ->
                                "আগের ফাইল ডিলিট করে স্ক্রিনশট বসাবেন?"
                            else -> "এই কাজটি করতে অনুমতি দেবেন?"
                        },
                    )
                    .setMessage(message)
                    .setPositiveButton(
                        when {
                            mcpTitle != null -> "হ্যাঁ, অনুমতি দিলাম"
                            isMoveOverwrite || isImportOverwrite ||
                                isScreenshotOverwrite -> "হ্যাঁ, বদলে দিন"
                            isCancelReminder -> "হ্যাঁ, বাতিল করুন"
                            isDelete -> "হ্যাঁ, ডিলিট করুন"
                            else -> "হ্যাঁ, অনুমতি দিলাম"
                        },
                    ) { _, _ ->
                        // Re-check at approval time, not just show
                        // time: delete/stop while the dialog was up
                        // denies, even if the tap lands first.
                        val allowed =
                            request.sessionId !in deletedSessionIds &&
                                request.sessionId !in
                                confirmationDeniedSessionIds
                        if (cont.isActive) {
                            cont.resume(
                                if (allowed) {
                                    ConfirmationOutcome.APPROVED
                                } else {
                                    ConfirmationOutcome.DECLINED
                                },
                            )
                        }
                    }
                    .setNegativeButton("না") { _, _ ->
                        if (cont.isActive) {
                            cont.resume(ConfirmationOutcome.DECLINED)
                        }
                    }
                    .setOnCancelListener {
                        if (cont.isActive) {
                            cont.resume(ConfirmationOutcome.DECLINED)
                        }
                    }
                    .create()
                dialog.setOnDismissListener {
                    openDialogs.remove(dialog)
                    if (activeConfirmationDialog === dialog) {
                        activeConfirmationDialog = null
                        activeConfirmationSessionId = null
                    }
                    if (cont.isActive) {
                        // Dismissed by destroy: nobody declined —
                        // the card simply cannot be answered.
                        cont.resume(
                            if (isDestroyed) {
                                ConfirmationOutcome.UNAVAILABLE
                            } else {
                                ConfirmationOutcome.DECLINED
                            },
                        )
                    }
                }
                openDialogs.add(dialog)
                activeConfirmationDialog = dialog
                activeConfirmationSessionId = request.sessionId
                cont.invokeOnCancellation {
                    // Engine timeout / turn stopped: close the card
                    // so it cannot be approved after the fact.
                    runOnUiThread { runCatching { dialog.dismiss() } }
                }
                runCatching { dialog.show() }.onFailure {
                    openDialogs.remove(dialog)
                    if (activeConfirmationDialog === dialog) {
                        activeConfirmationDialog = null
                        activeConfirmationSessionId = null
                    }
                    if (cont.isActive) {
                        cont.resume(ConfirmationOutcome.UNAVAILABLE)
                    }
                }
            }
        }
    }

    /**
     * After keys are added in bulk (Keys tab has no callback into
     * here), a grown key count on resume / leaving the Keys tab
     * arms one background health check so dead new keys surface
     * early. First observation only sets the baseline.
     */
    private fun checkKeyCountForHealth() {
        lifecycleScope.launch(Dispatchers.IO) {
            val count = runCatching {
                KeyStore(applicationContext).count()
            }.getOrNull() ?: return@launch
            val previous = lastKnownKeyCount.getAndSet(count)
            if (previous >= 0 && count > previous) {
                runCatching {
                    HealthScheduler.runNow(applicationContext)
                }
            }
        }
    }

    /**
     * Light/dark choice. Both palettes exist (values + values-night)
     * but were only reachable through the system setting; the choice
     * persists in a UI-owned prefs file and applies at startup.
     * Default follows the system.
     */
    private fun showThemeDialog() {
        val labels = arrayOf("Follow phone setting", "Light", "Dark")
        val modes = intArrayOf(
            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
            AppCompatDelegate.MODE_NIGHT_NO,
            AppCompatDelegate.MODE_NIGHT_YES,
        )
        val current = getSharedPreferences(THEME_PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_THEME_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        trackDialog(AlertDialog.Builder(this)
            .setTitle("Theme")
            .setSingleChoiceItems(labels, modes.indexOf(current)) { dialog, which ->
                getSharedPreferences(THEME_PREFS, Context.MODE_PRIVATE)
                    .edit().putInt(KEY_THEME_MODE, modes[which]).commit()
                dialog.dismiss()
                // Recreates the activity if the effective mode flips;
                // onConfigurationChanged covers the uiMode configChange.
                AppCompatDelegate.setDefaultNightMode(modes[which])
            }
            .setNegativeButton(R.string.cancel, null)
            .show())
    }

    private fun applySavedTheme() {
        val mode = getSharedPreferences(THEME_PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_THEME_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        if (AppCompatDelegate.getDefaultNightMode() != mode) {
            AppCompatDelegate.setDefaultNightMode(mode)
        }
    }

    /** Header avatar tap: "is working" panel with avatar-edit hook. */
    private fun showWorkingPanel(
        initialTab: WorkingTab = WorkingTab.ACTIVITY,
    ) {
        if (workingPanel?.isShowing == true) {
            workingPanel?.selectTab(initialTab)
            workingPanel?.refresh()
            return
        }
        workingPanelUid = currentUid()
        workingPanel = WorkingPanel.show(
            this,
            WorkingPanelHooks(
                onEditAvatarClick = { avatarPicker.showDialog() },
                onIdentityChanged = { refreshAvatars() },
                sessionsProvider = { providerSessions() },
                onSignInClick = { startSignIn() },
                onSignOutClick = { startSignOut() },
                currentSessionId = { currentSessionId },
                liveToolSteps = {
                    chatAdapter.snapshot()
                        .filterIsInstance<ChatItem.ToolStep>()
                },
                liveThinking = { chatAdapter.thinkingSteps() },
                // Restored persisted slices for the open chat
                // only: a stale restore (chat already left, or
                // blank current session mid-delete) yields none.
                // The panel re-checks each row's sessionId too.
                restoredSlices = {
                    if (currentSessionId.isNotBlank() &&
                        restoredSliceSessionId == currentSessionId
                    ) {
                        restoredSliceStates
                    } else {
                        emptyList()
                    }
                },
                browserState = {
                    browserFragment?.controller?.let { ctrl ->
                        WorkingBrowserState(
                            url = ctrl.currentUrl,
                            title = ctrl.currentTitle,
                            paused = ctrl.paused,
                            canGoBack = ctrl.canGoBack,
                            canGoForward = ctrl.canGoForward,
                            actionsUsed = ctrl.actionsUsed,
                            actionsRemaining = ctrl.actionsRemaining,
                        )
                    }
                },
                onOpenBrowserTab = {
                    navigateToPage(TAB_BROWSER)
                },
                cookieVaultUid = currentUid(),
                onSessionClick = { sessionId ->
                    val stored = cachedStoredSessions
                        .firstOrNull { it.id == sessionId }
                    if (stored != null) ensureUiSession(stored)
                    selectSession(sessionId, closeDrawer = true)
                    navigateToPage(TAB_CHAT)
                },
            ),
            initialTab = initialTab,
        )
    }

    /**
     * Identity-tab sign-in: Google account picker via the panel's
     * shared [com.farid.websitebuilder.auth.AuthManager] (one instance,
     * one Firebase listener). Null intent = Firebase not configured in
     * this build — say so, never crash.
     */
    private fun startSignIn() {
        val intent = WorkingPanel.auth(this).signInIntent()
        if (intent == null) {
            toast("Google sign-in isn't set up in this build.")
            return
        }
        runCatching { signInLauncher.launch(intent) }
            .onFailure { toast("Couldn't open sign-in — try again.") }
    }

    /** Signed-in uid for per-account stores; "local" signed-out. */
    private fun currentUid(): String =
        runCatching { WorkingPanel.auth(this).currentUser()?.uid }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: "local"

    /**
     * Persisted-session pairing restore (once per process, from
     * startup services): a Firebase session that survived process
     * death never re-ran the site handoff, so a pairing that was
     * never minted, cleared on account mismatch, or lost to a
     * storage reset stayed missing until a manual re-sign-in.
     * Only when no usable pairing is stored for the current uid —
     * a stored pairing makes no extra site call. Serialised with
     * sign-in/out via [authMutex] tryLock: if either is already in
     * flight it owns the pairing outcome, so skip instead of
     * queueing a second handoff behind it. signInToSite +
     * SiteClient.signIn re-validate the uid around the network
     * call and fail closed on mismatch. Best-effort and silent:
     * failure retries next process start, never blocks the UI.
     */
    private fun restoreSitePairingIfNeeded() {
        val appContext = applicationContext
        appScope.launch {
            if (!authMutex.tryLock()) return@launch
            try {
                val auth = WorkingPanel.auth(appContext)
                val uid = runCatching { auth.currentUser()?.uid }
                    .getOrNull()?.takeIf { it.isNotBlank() }
                    ?: return@launch
                val needsRestore = runCatching {
                    SiteClient(appContext).needsPairingRestore(uid)
                }.getOrDefault(false)
                if (!needsRestore) return@launch
                try {
                    auth.signInToSite()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Silent: next process start retries.
                }
            } finally {
                authMutex.unlock()
            }
        }
    }

    /** Account-picker result: Firebase session, then site pairing.
     *  Runs on the process scope: activity death mid-exchange must
     *  not cancel completion after the auth code was consumed. */
    private fun onSignInResult(data: Intent?) {
        val auth = WorkingPanel.auth(this)
        val appContext = applicationContext
        appScope.launch {
            // Serialised with sign-out: overlapping auth operations
            // on the parallel IO scope used to clear/set account
            // state in either order.
            authMutex.withLock {
            auth.handleSignInResult(data).fold(
                onSuccess = { user ->
                    val prefs = Prefs.get(appContext)
                    prefs.accountEmail = user.email.orEmpty()
                    prefs.accountDisplayName = user.displayName.orEmpty()
                    // Hand the Firebase ID token to the site so this
                    // device keeps its pairing (AuthManager contract).
                    // Best-effort: Firebase sign-in already succeeded,
                    // a site/network failure must not undo it.
                    val paired = try {
                        // AuthManager handoff: expectedUid check +
                        // forced-refresh retry on a 401 (auth M2).
                        auth.signInToSite()?.pairingStored ?: false
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        false
                    }
                    // Drop any debounced sync scheduled under a
                    // previous account before pulling this one's.
                    runCatching { ChatSync(appContext).cancelPending() }
                    // Fresh sign-in: pull this account's cloud chats
                    // now, not only at next process start; register
                    // the push token under the new account; re-key
                    // the browser cookie vault to this uid.
                    // Via App: restore + scheduleSyncAll + drawer
                    // broadcast discipline, not a bare restoreAll.
                    App.restoreCloudChats()
                    PushTokenRegistrar.registerCurrentToken(appContext)
                    withContext(Dispatchers.Main) {
                        if (isFinishing || isDestroyed) {
                            // onResume re-checks uid and rehosts /
                            // re-filters then; nothing is lost.
                            return@withContext
                        }
                        toast(
                            if (paired) "Signed in ✓"
                            else "Signed in — couldn't link with the site; " +
                                "check your internet and try again."
                        )
                        // Account-scoping notice arrives via the
                        // scopeNoticeEvents collector (startup).
                        if (lastSeenUid != null &&
                            lastSeenUid != currentUid()
                        ) {
                            clearAccountScopedUiState()
                        }
                        lastSeenUid = currentUid()
                        rehostBrowserIfUidChanged()
                        refreshStoredSessionsAsync()
                        refreshPanelAfterAuthChange()
                        sideMenu?.refresh()
                    }
                },
                onFailure = { error ->
                    withContext(Dispatchers.Main) {
                        if (isFinishing || isDestroyed) return@withContext
                        // Backing out of the picker is not an error.
                        if (error.message != "Sign-in was cancelled.") {
                            toast("Sign-in failed: ${error.message}")
                        }
                        // Scope failure can land AFTER Firebase
                        // sign-in succeeded: the uid has changed
                        // even though this is the failure branch.
                        // Re-key browser + drawer now — the activity
                        // is already resumed, so onResume's uid
                        // check will not re-fire, and browsing as
                        // the previous account is the isolation
                        // failure the rehost exists to prevent.
                        val uid = currentUid()
                        if (uid != browserUid ||
                            (lastSeenUid != null && uid != lastSeenUid)
                        ) {
                            lastSeenUid = uid
                            clearAccountScopedUiState()
                            rehostBrowserIfUidChanged()
                            refreshStoredSessionsAsync()
                            refreshPanelAfterAuthChange()
                            sideMenu?.refresh()
                        } else {
                            workingPanel?.refresh()
                        }
                    }
                },
            )
            }
        }
    }

    /**
     * The panel captures cookieVaultUid at open time; after an
     * account change its vault status would read the old uid.
     * Recreate it (same identity tab) so hooks rebind fresh.
     */
    private fun refreshPanelAfterAuthChange() {
        if (workingPanel?.isShowing == true) {
            workingPanel?.dismiss()
            workingPanel = null
            showWorkingPanel(WorkingTab.IDENTITY)
        }
    }

    /** Identity-tab sign-out: flush sync, push device doc, cookie
     *  jar + WebView storage, Firebase, cancel pending sync, site
     *  pairing, saved account. Process scope so activity death
     *  cannot leave account state half-cleared. */
    private fun startSignOut() {
        val appContext = applicationContext
        // The account the user tapped sign-out FOR (M11): if a
        // queued sign-in changed the account while this waited on
        // the mutex, abort instead of signing out the new account.
        val tappedUid = currentUid().takeIf { it != "local" }
        if (tappedUid == null) {
            toast("Not signed in.")
            return
        }
        var ownedIds = emptySet<String>()
        appScope.launch {
            authMutex.withLock {
            if (currentUid() != tappedUid) {
                withContext(Dispatchers.Main) {
                    if (!isDestroyed) {
                        toast("The account changed — not signed out.")
                        refreshStoredSessionsAsync()
                        refreshPanelAfterAuthChange()
                    }
                }
                return@withLock
            }
            // Resolve the browser fragment inside the lock too.
            val fragmentAtSignOut = browserFragment
            // Owned ids from ANY store (sidecar/session/workspace),
            // captured before prepareSignOut clears drafts.
            ownedIds = runCatching {
                ChatSync(appContext).ownedChatIdsForCurrentAccount()
            }.getOrDefault(emptySet())
            // Bounded flush + owned-draft clear + epoch bump, all
            // while the uid is still valid (ChatSync hook). No
            // extra timeout wrap: prepareSignOut bounds itself.
            // Push-token unregister is awaited inside
            // AuthManager.signOut — no duplicate call here.
            runCatching { ChatSync(appContext).prepareSignOut() }
            // Sequenced browser clear (browser H1/H2), awaited BEFORE
            // Firebase sign-out/rehost: harvest into the outgoing
            // uid's vault, wipe persistent WebView storage, clear the
            // runtime jar (confirmed). Idempotent — the rehost below
            // re-preparing is a no-op. Encrypted vault stays for the
            // same uid's next sign-in.
            if (fragmentAtSignOut != null) {
                runCatching { fragmentAtSignOut.prepareForAccountSwitch() }
            } else {
                runCatching {
                    BrowserFragment.clearProfileStorageAndJar(appContext)
                }
            }
            WorkingPanel.auth(appContext).signOut()
            // No unconditional SiteClient.clearPairing() here
            // (auth-keys): AuthManager.signOut already clears the
            // pairing owner-guarded (clearPairingIfOwner). An
            // unconditional clear after a cancelled switch — or
            // after a queued sign-in bound a new pairing — would
            // wipe a pairing that is not the outgoing account's.
            // prepareSignOut already bumped the sync epoch; a second
            // cancelPending here could cancel a new account's sync
            // scheduled in between.
            // Cancelled switch: sign-out did not take (same uid
            // still signed in). Resume the browser and STOP: do
            // not clear account prefs/drafts/caches or toast
            // success for a sign-out that did not happen (M3).
            // (prepareSignOut already cleared owned workspace
            // drafts; that part cannot be undone from here.)
            if (currentUid() == tappedUid) {
                var resumed = true
                if (fragmentAtSignOut != null &&
                    fragmentAtSignOut === browserFragment
                ) {
                    resumed = runCatching {
                        fragmentAtSignOut.resumeAfterCancelledSwitch()
                    }.getOrDefault(false)
                }
                withContext(Dispatchers.Main) {
                    if (!isDestroyed) {
                        toast(
                            if (resumed) {
                                "Couldn't sign out — try again."
                            } else {
                                "Couldn't sign out, and the browser couldn't be " +
                                    "restored either — reopen the app."
                            },
                        )
                        lastSeenUid = currentUid()
                        refreshStoredSessionsAsync()
                        refreshPanelAfterAuthChange()
                        sideMenu?.refresh()
                    }
                }
                return@withLock
            }
            val prefs = Prefs.get(appContext)
            prefs.clearAccount()
            prefs.unsentDraft = ""
            // Outgoing account's message-cache copies leave prefs;
            // SessionStore rows stay for its next sign-in.
            if (ownedIds.isNotEmpty()) {
                val editor = this@MainActivity.prefs.edit()
                ownedIds.forEach { editor.remove(messagesKey(it)) }
                editor.apply()
            }
            withContext(Dispatchers.Main) {
                clearAccountScopedUiState()
                ownedIds.forEach { id ->
                    noteDraftChanged(id)
                    composerDrafts.remove(id)
                    // prepareSignOut already cleared workspace
                    // drafts; forgetting the id stops persistDrafts
                    // re-clearing under the next account.
                    synchronized(persistLock) {
                        persistedDraftIds.remove(id)
                    }
                    draftSaveJobs.remove(id)?.cancel()
                    messageCache.remove(id)
                    statusBySession.remove(id)
                    cacheGenerations.merge(id, 1, Int::plus)
                }
                persistDrafts()
                if (currentSessionId in ownedIds &&
                    ::etComposer.isInitialized
                ) {
                    etComposer.text.clear()
                }
                if (isFinishing || isDestroyed) return@withContext
                toast("Signed out.")
                lastSeenUid = currentUid()
                rehostBrowserIfUidChanged()
                // Owner-filtered refresh prunes the outgoing
                // account's chats from the drawer / open chat.
                refreshStoredSessionsAsync()
                refreshPanelAfterAuthChange()
                sideMenu?.refresh()
            }
            }
        }
    }

    private fun refreshAvatars() {
        val name = Prefs.get(this).assistantName
        if (::avatarHeader.isInitialized) avatarHeader.refresh(name)
        // In-chat assistant bubble / thinking-row avatars too:
        // without this they kept the old photo/name until recycle.
        if (::chatAdapter.isInitialized) chatAdapter.refreshAvatars()
        workingPanel?.refreshAvatar()
        callPanel?.refreshAvatar()
    }

    /** Save the composer's current text under the open chat's id. */
    private fun stashComposerDraft() {
        if (!::etComposer.isInitialized) return
        // Only for a chat that still exists (not a just-deleted one).
        // Even if the chat vanished from the list (merge-switch),
        // its composer text is stashed, not lost (L3). Only a
        // deleted/blank chat has nowhere to stash to.
        if (currentSessionId.isBlank() ||
            currentSessionId in deletedSessionIds
        ) {
            return
        }
        val text = etComposer.text.toString()
        noteDraftChanged(currentSessionId)
        if (text.isEmpty()) composerDrafts.remove(currentSessionId)
        else composerDrafts[currentSessionId] = text
        persistDrafts(changedId = currentSessionId)
    }

    private fun newSession(space: SideMenuSpace? = null) {
        // Inside a space the session must exist in SessionStore with
        // projectId = space id, or the side-menu space filter/count
        // can never see it. Plain new chat keeps the UI-only flow
        // until its first turn lands in the store.
        val session = UiSession(
            id = UUID.randomUUID().toString(),
            title = DEFAULT_SESSION_TITLE,
            updatedAt = System.currentTimeMillis(),
        )
        sessions.add(0, session)
        // UI-only until the store row is confirmed (space chats
        // too): a refresh merge completing before the async upsert
        // must not yank the just-opened chat as "not found".
        uiOnlySessionIds.add(session.id)
        persistSessionSets()
        if (space != null) {
            // Create the store row off the main thread under the
            // same id the UI already selected.
            val appContext = applicationContext
            val uidAtCreate = currentUid()
            appScope.launch {
                // Delete-before-upsert must win: upsertSession is the
                // explicit-revive path and clears the tombstone. An
                // account switch before the upsert must not stamp
                // the row under the new account (L3).
                if (session.id !in deletedSessionIds &&
                    currentUid() == uidAtCreate
                ) {
                    runCatching {
                        SessionStore(appContext).upsertSession(
                            Session(
                                id = session.id,
                                // Live title: the user may already
                                // have sent (title from first text).
                                title = session.title,
                                projectId = space.id,
                                updatedAtMs = session.updatedAt,
                            )
                        )
                    }
                    // Deleted while the upsert was in flight: finish
                    // the delete after it, never revive the row.
                    if (session.id in deletedSessionIds) {
                        deleteChatEverywhere(session.id)
                    }
                }
                withContext(Dispatchers.Main) {
                    // Upsert landed (or the chat was deleted): the
                    // store row is authoritative now. On upsert
                    // failure the id stays ui-only only if no row
                    // exists; the refresh merge removes it from
                    // ui-only when the row appears.
                    if (session.id in deletedSessionIds) {
                        uiOnlySessionIds.remove(session.id)
                        persistSessionSets()
                    }
                    refreshStoredSessionsAsync()
                    sideMenu?.refresh()
                }
            }
        }
        saveSessions()
        refreshDrawerEmpty()
        selectSession(session.id, closeDrawer = true)
        navigateToPage(TAB_CHAT)
        // Compose: land ready to type (focus + keyboard).
        etComposer.requestFocus()
        val imm = getSystemService(
            android.view.inputmethod.InputMethodManager::class.java
        )
        imm?.showSoftInput(
            etComposer,
            android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT,
        )
    }

    private fun selectSession(sessionId: String, closeDrawer: Boolean) {
        val session = sessions.firstOrNull { it.id == sessionId }
        if (session == null) {
            // Unknown/pruned id: never silently open an unrelated
            // chat. (Empty list at startup is handled by
            // loadSessions creating a fresh chat first.)
            if (sessions.isEmpty()) {
                newSession()
            } else if (sessionId.isNotBlank()) {
                toast("This chat is no longer available.")
                refreshStoredSessionsAsync()
            }
            return
        }
        // Unknown-owner row never opens (pass-5 H4): only rows a
        // refresh resolved (owner map/cache), store-visible rows,
        // or ui-only chats created here may open. Anything else
        // waits for the owner-filtered refresh to resolve it.
        val ownerResolved = session.id in ownerHashBySession ||
            sessionOwnerCache.containsKey(session.id) ||
            session.id in uiOnlySessionIds ||
            cachedStoredSessions.any { it.id == session.id }
        if (!ownerResolved) {
            toast("This chat can't be verified — try again in a bit.")
            refreshStoredSessionsAsync()
            return
        }
        // Known-foreign chat never opens under this account (H3).
        val knownOwner = ownerHashBySession[session.id]
            ?: sessionOwnerCache[session.id].orEmpty()
        if (knownOwner.isNotBlank() && knownOwner != OWNER_UNOWNED) {
            val mine = runCatching {
                ChatSync(applicationContext).currentOwnerHash()
            }.getOrNull()
            if (knownOwner != mine) {
                toast("This chat belongs to another account.")
                refreshStoredSessionsAsync()
                return
            }
        }
        val switching = session.id != currentSessionId
        if (switching) navigationGeneration++
        if (switching) {
            // Per-chat composer: stash the outgoing chat's unsent
            // text, restore the incoming chat's (or clear).
            stashComposerDraft()
            if (::chatAdapter.isInitialized) {
                ActionHistoryRestore.stashSteps(
                    toolStepsBySession,
                    currentSessionId,
                    chatAdapter.toolSteps(),
                )
                // All thinking steps, not just the live row:
                // preserved previous-turn thoughts belong to
                // their turns' cards and must survive the switch.
                thinkingBySession[currentSessionId] =
                    chatAdapter.thinkingSteps()
                        .takeLast(
                            ActionHistoryRestore.MAX_STEPS_PER_CHAT,
                        )
            }
            currentSessionId = session.id
            publishForegroundChat()
            refreshActivityFeed?.invoke(false)
            if (::etComposer.isInitialized) {
                val draft = composerDrafts[session.id].orEmpty()
                etComposer.setText(draft)
                etComposer.setSelection(etComposer.text.length)
            }
            // Cache miss: pull the workspace/synced draft async.
            loadDraftAsync(session.id)
            // Per-chat mode + status/transcript: nothing leaks from
            // the previous chat. Call UI rebinds only if the call
            // belongs to the newly opened chat.
            restoreModeForSession(session.id)
            if (App.activeCallSessionId != session.id) {
                val transcript =
                    findViewById<TextView>(R.id.tvCallTranscript)
                transcript.visibility = View.GONE
                transcript.text = ""
            }
            refreshWorkingUi()
        }
        // Per-chat attachments: chips stash/restore with the chat.
        attachmentPicker?.switchChat(session.id)
        // Per-chat activity feed: restore this chat's persisted
        // slice rows (live rows for it win in the render filter).
        restoreSliceStatesAsync(session.id)
        // Per-chat preview/files, resolved off the main thread.
        resolveProjectPathAsync(session.id)
        prefs.edit().putString(KEY_CURRENT_SESSION, currentSessionId)
            .apply()
        Prefs.get(this).activeSessionId = currentSessionId
        // Workspace active-chat marker too (relaunch reopen target),
        // off the main thread: it is a file write.
        val activeId = currentSessionId
        if (activeId.isNotBlank()) {
            val appContext = applicationContext
            appScope.launch {
                runCatching {
                    ChatWorkspaceStore(appContext)
                        .saveActiveSessionId(activeId)
                }
            }
        }
        tvTitle.text = session.title
        // Scroll to bottom only on an actual switch; reselection /
        // resume reload preserves the reading position.
        loadMessagesAsync(session.id, scrollToBottom = switching)
        refreshWorkingUi()
        if (closeDrawer) drawer.closeDrawer(Gravity.START)
    }

    /**
     * Load [sessionId]'s persisted slice rows off the main thread
     * and re-render the feed. Skipped when already restored for this
     * chat (reselection/resume must not restart the terminal
     * linger); a switch away and back reloads, so the checklist
     * shows again on reopen.
     */
    private fun restoreSliceStatesAsync(sessionId: String) {
        if (sessionId.isBlank()) {
            // Blank session owns no slices: drop any stale restore
            // so it cannot surface under a later blank state.
            restoredSliceSessionId = ""
            restoredSliceStates = emptyList()
            return
        }
        if (restoredSliceSessionId == sessionId) {
            refreshActivityFeed?.invoke(false)
            return
        }
        restoredSliceSessionId = sessionId
        restoredSliceStates = emptyList()
        refreshActivityFeed?.invoke(false)
        val appContext = applicationContext
        lifecycleScope.launch {
            val restored = withContext(Dispatchers.IO) {
                runCatching {
                    Wiring.restoredSliceStates(appContext, sessionId)
                }.getOrDefault(emptyList())
            }
            if (isDestroyed || sessionId != currentSessionId ||
                restoredSliceSessionId != sessionId ||
                sessionId in deletedSessionIds
            ) {
                return@launch
            }
            restoredSliceStates = restored
            refreshActivityFeed?.invoke(false)
            // Panel may already be open (opened before the restore
            // landed): re-render so the restored rows appear now,
            // not only on the panel's next ticker rebuild.
            if (workingPanel?.isShowing == true) {
                workingPanel?.refresh()
            }
        }
    }

    /** Load + merge messages off the main thread; stale loads for a
     *  chat the user already left are dropped by generation. */
    private fun loadMessagesAsync(
        sessionId: String,
        scrollToBottom: Boolean = true,
    ) {
        val generation = ++loadGeneration
        val appContext = applicationContext
        // Snapshot what is on screen NOW: only bubbles appended
        // after this point are the tail. Live bubbles carry random
        // UUIDs while the load returns store ids, so "id not in
        // loaded set" re-appended every displayed twin (2x bubbles
        // on every same-chat reload).
        val snapshotIds = if (::chatAdapter.isInitialized) {
            chatAdapter.snapshot().map { it.id }.toSet()
        } else {
            emptySet()
        }
        val snapshotStepList = if (::chatAdapter.isInitialized) {
            chatAdapter.toolSteps()
        } else {
            emptyList()
        }
        val snapshotSteps = snapshotStepList.associateBy { it.id }
        val snapshotThinkingList = if (::chatAdapter.isInitialized) {
            chatAdapter.thinkingSteps()
        } else {
            emptyList()
        }
        val snapshotThinkingById =
            snapshotThinkingList.associateBy { it.id }
        // Same-chat reload: the on-screen steps/thoughts are this
        // chat's and are the base (the switch stash may be stale
        // or absent). Chat switch: they are the previous chat's,
        // so only changes during the load may join (below).
        val snapshotIsThisChat = displayedSessionId == sessionId
        // Reading anchor for same-chat reloads.
        val layoutManager = rvChat.layoutManager as? LinearLayoutManager
        val anchorPos = layoutManager?.findFirstVisibleItemPosition() ?: -1
        val anchorOffset = if (anchorPos >= 0) {
            layoutManager?.findViewByPosition(anchorPos)?.top ?: 0
        } else {
            0
        }
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                loadMessages(appContext, sessionId)
            }
            if (generation != loadGeneration ||
                sessionId != currentSessionId || isDestroyed
            ) {
                return@launch
            }
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                eventsMissedWhileStopped = true
                return@launch
            }
            // A bubble appended while this load was in flight must
            // not be overwritten by the older snapshot: it is one
            // whose id was not on screen when the load started.
            // (Generation guard: appends for another chat imply a
            // switch, which bumped the generation and dropped us.)
            val loadedMessages = items.filterIsInstance<ChatItem.Message>()
            val loadedIds = loadedMessages.map { it.id }.toSet()
            // Dedupe by id only: text+time matching dropped a
            // genuinely new identical bubble appended in the window.
            val appendedTail = chatAdapter.snapshot().filter { item ->
                item is ChatItem.Message &&
                    item.id !in snapshotIds &&
                    item.id !in loadedIds
            }
            // Tool steps appended/updated during the load survive:
            // merge them over the switch-time stash by id. On a
            // same-chat reload the on-screen steps are the base,
            // or steps never stashed would vanish.
            val liveSteps = chatAdapter.toolSteps().filter { step ->
                snapshotSteps[step.id] != step
            }
            // Restored (persisted) steps are the base; the live
            // stash / on-screen / during-load steps merge over
            // them by id (terminal beats RUNNING either way, so a
            // missed finish broadcast cannot resurrect a spinner
            // and a live finish is never erased by a stale row).
            val restoredSteps =
                items.filterIsInstance<ChatItem.ToolStep>()
            val liveOverlay = toolStepsBySession[sessionId].orEmpty() +
                (if (snapshotIsThisChat) {
                    snapshotStepList
                } else {
                    emptyList()
                }) + liveSteps
            val mergedSteps = ActionHistoryRestore.mergeSteps(
                restoredSteps, liveOverlay,
            )
            // No live turn for this chat (relaunch after process
            // death, background turn already over): a step still
            // RUNNING never finished — close it as interrupted
            // instead of spinning forever.
            val serviceState = AgentWorkService.state.value
            val turnActive = runningChatId == sessionId ||
                sessionId in localWorkingChatIds ||
                (serviceState.running &&
                    serviceState.chatId == sessionId) ||
                sessionId in serviceState.queuedChatIds ||
                App.activeCallSessionId == sessionId
            val steps = if (turnActive) {
                mergedSteps
            } else {
                ActionHistoryRestore.sweepRunning(
                    mergedSteps, System.currentTimeMillis(),
                )
            }
            ActionHistoryRestore.stashSteps(
                toolStepsBySession, sessionId, steps,
            )
            // Thinking steps survive the submit (they are not in
            // the persisted messages): switch-away stash, then
            // same-chat on-screen thoughts, then anything
            // appended/updated during the load (live working row
            // included) — preserved previous-turn thoughts keep
            // their turns' cards instead of only the live row
            // coming back.
            val thinkingById =
                LinkedHashMap<String, ChatItem.Thinking>()
            thinkingBySession[sessionId].orEmpty()
                .forEach { thinkingById[it.id] = it }
            if (snapshotIsThisChat) {
                snapshotThinkingList.forEach {
                    thinkingById[it.id] = it
                }
            }
            chatAdapter.thinkingSteps()
                .filter { snapshotThinkingById[it.id] != it }
                .forEach { thinkingById[it.id] = it }
            chatAdapter.workingRow(sessionId)?.let {
                thinkingById[it.id] = it
            }
            val thinking = thinkingById.values.toList()
            chatAdapter.boundSessionId = sessionId
            // Tail-append is safe: submit interleaves stamped
            // steps/thinking into the transcript by timestamp,
            // so each turn groups into its own Action history
            // card instead of one merged card at the bottom.
            chatAdapter.submit(
                loadedMessages + appendedTail + steps + thinking,
                sessionId,
            )
            displayedSessionId = sessionId
            // Adapter now shows this chat: re-sync working state
            // so a running/queued chat's thinking row + chip are
            // live immediately, not only on the next status/tool
            // event (submit above replaced the whole store).
            refreshWorkingUi()
            refreshEmptyState()
            // Adapter now shows this chat: re-evaluate the feed
            // (a live tool event during the load was held back).
            refreshActivityFeed?.invoke(false)
            when {
                pendingScrollPosition >= 0 -> {
                    val pos = pendingScrollPosition
                        .coerceAtMost(chatAdapter.itemCount - 1)
                    if (pos >= 0) {
                        (rvChat.layoutManager as? LinearLayoutManager)
                            ?.scrollToPositionWithOffset(
                                pos, pendingScrollOffset,
                            )
                    }
                    pendingScrollPosition = -1
                }
                scrollToBottom && chatAdapter.itemCount > 0 ->
                    rvChat.scrollToPosition(chatAdapter.itemCount - 1)
                anchorPos >= 0 && chatAdapter.itemCount > 0 ->
                    (rvChat.layoutManager as? LinearLayoutManager)
                        ?.scrollToPositionWithOffset(
                            anchorPos.coerceAtMost(
                                chatAdapter.itemCount - 1,
                            ),
                            anchorOffset,
                        )
            }
        }
    }

    private fun resolveProjectPathAsync(sessionId: String) {
        projectPathCache[sessionId]?.let { path ->
            previewFragment?.setProjectDir(path)
            filesFragment()?.setProjectDir(path)
            return
        }
        val appContext = applicationContext
        lifecycleScope.launch {
            val path = withContext(Dispatchers.IO) {
                runCatching {
                    ProjectFiles.forProject(appContext, sessionId)
                        .root.absolutePath
                }.getOrNull()
            } ?: return@launch
            projectPathCache[sessionId] = path
            if (sessionId == currentSessionId && !isDestroyed) {
                previewFragment?.setProjectDir(path)
                filesFragment()?.setProjectDir(path)
            }
        }
    }

    /** Re-read the store session list off the main thread and merge
     *  it in (store rows authoritative; UI-only empties kept).
     *  Owner-filtered: another account's chats never reach the
     *  drawer; signed out, only unowned local chats show. */
    private fun refreshStoredSessionsAsync() {
        val generation = ++refreshGeneration
        val uidAtRead = currentUid()
        val appContext = applicationContext
        lifecycleScope.launch {
            val refreshed = withContext(Dispatchers.IO) {
                runCatching {
                    // Drawer listing from ChatSync.visibleSessions:
                    // owner across ALL stores, fail-closed — never
                    // an unfiltered list filtered by one stamp.
                    val sync = ChatSync(appContext)
                    val visible = sync.visibleSessions()
                    // Batch owner read (pass-5 M3): per-row
                    // ownerHashOf re-parsed every store per chat.
                    val ownerMap = sync.ownerHashesOf(
                        visible.map { it.id },
                    )
                    // Corrupt-owner rows are hidden fail-closed;
                    // surface them (H6) instead of losing them
                    // silently.
                    val corrupt = runCatching {
                        sync.corruptOwnerSessions(
                            SessionStore(appContext).listSessions(),
                        )
                    }.getOrDefault(emptyList())
                    Triple(visible, ownerMap, corrupt)
                }.getOrNull()
            } ?: return@launch // read failed: keep current list
            val (stored, owners, corruptRows) = refreshed
            // Stale refresh (a newer one started, or a delete landed
            // meanwhile) must not repopulate the cache.
            if (isDestroyed || generation != refreshGeneration) {
                return@launch
            }
            // Read under account A, landed after a switch: merging
            // would re-list A's chats under B/signed-out (M9).
            if (currentUid() != uidAtRead) {
                refreshStoredSessionsAsync()
                return@launch
            }
            ownerHashBySession = owners
            owners.forEach { (id, owner) ->
                if (owner.isNotBlank()) sessionOwnerCache[id] = owner
                else sessionOwnerCache.remove(id)
            }
            cachedStoredSessions =
                stored.filter { it.id !in deletedSessionIds }
            if (!lifecycle.currentState
                    .isAtLeast(Lifecycle.State.STARTED)
            ) {
                // Merge side-effects (switch/toast) wait for STARTED;
                // onResume re-refreshes via this flag (M9).
                eventsMissedWhileStopped = true
                return@launch
            }
            // H6 recovery surface: corrupt-owner chats stay hidden
            // (fail-closed) but the user is told they exist and
            // are not deleted — once per distinct set per process.
            val corruptIds = corruptRows.map { it.id }
                .filter { it !in deletedSessionIds }.toSet()
            if (corruptIds.isNotEmpty() &&
                corruptIds != corruptNoticeShownFor
            ) {
                corruptNoticeShownFor = corruptIds
                toast(
                    "Some chats are hidden because their ownership " +
                        "can't be verified — they haven't been deleted. " +
                        "Sign in to your account again and check.",
                )
            }
            mergeStoredSessions(cachedStoredSessions)
        }
    }

    private fun mergeStoredSessions(stored: List<Session>) {
        val storedUi = stored
            .filter { it.id !in deletedSessionIds }
            .map {
                UiSession(
                    id = it.id,
                    title = normalizeSessionTitle(it.title),
                    updatedAt = it.updatedAtMs,
                )
            }
        val storedIds = storedUi.map { it.id }.toSet()
        uiOnlySessionIds.removeAll(storedIds)
        // Only UI-only empties survive a merge. The open chat gets
        // no exemption: deleted elsewhere / owned by the previous
        // account, it must close instead of staying sendable.
        val uiOnly = sessions.filter {
            it.id in uiOnlySessionIds &&
                it.id !in storedIds && it.id !in deletedSessionIds
        }
        val merged = (storedUi + uiOnly)
            .sortedByDescending { it.updatedAt }
        val openVanished = currentSessionId.isNotBlank() &&
            merged.none { it.id == currentSessionId } &&
            sessions.any { it.id == currentSessionId }
        sessions.clear()
        sessions.addAll(merged)
        saveSessions()
        persistSessionSets()
        sideMenu?.refresh()
        when {
            merged.isEmpty() -> {
                if (openVanished) {
                    toast("This chat is no longer available.")
                }
                currentSessionId = ""
                newSession()
            }
            sessions.none { it.id == currentSessionId } -> {
                if (openVanished) {
                    toast("This chat is no longer available.")
                }
                selectSession(sessions.first().id, closeDrawer = false)
            }
        }
    }

    /**
     * Delete a chat everywhere: stop its running turn/call first (or
     * the engine's next append resurrects it), record a local
     * tombstone, then ChatSync.deleteChat (cloud tombstone) +
     * ChatWorkspaceStore.deleteWorkspace (draft/notes/project files)
     * off the main thread. The side menu confirms before calling.
     */
    /** Register [onOutcome]; true when this call starts the delete. */
    private fun registerDeleteWaiter(
        sessionId: String,
        onOutcome: (DeleteChatOutcome) -> Unit,
    ): Boolean = synchronized(deleteOutcomeWaiters) {
        val waiters = deleteOutcomeWaiters[sessionId]
        if (waiters != null) {
            waiters.add(onOutcome)
            false
        } else {
            deleteOutcomeWaiters[sessionId] = mutableListOf(onOutcome)
            true
        }
    }

    private fun hasDeleteWaiter(sessionId: String): Boolean =
        deleteOutcomeWaiters.containsKey(sessionId)

    /** Deliver the definitive outcome to every waiter, on Main. */
    private fun deliverDeleteOutcome(
        sessionId: String,
        outcome: DeleteChatOutcome,
    ) {
        val waiters = synchronized(deleteOutcomeWaiters) {
            deleteOutcomeWaiters.remove(sessionId)
        } ?: return
        Handler(Looper.getMainLooper()).post {
            waiters.forEach { waiter ->
                runCatching { waiter(outcome) }
            }
        }
    }

    private fun deleteSession(
        sessionId: String,
        onOutcome: (DeleteChatOutcome) -> Unit,
    ) {
        // Parity UI H3: re-entry joins the in-flight delete; the
        // outcome is reported only when ownership + local delete
        // have definitively resolved — never up front.
        if (!registerDeleteWaiter(sessionId, onOutcome)) return
        if (isDestroyed) {
            // Side-menu dialog outlived this instance: persist the
            // tombstone synchronously (a kill before the coroutine
            // runs must not lose the delete), verify ownership
            // off-main, then delete and nudge the live instance to
            // refresh. On ownership refusal deleteChatEverywhere
            // retires the tombstone and refreshes instead.
            val appContext = applicationContext
            // Companion set + sequence-stamped commit: a prefs
            // read-modify-write here raced the live instance's
            // whole-set write and could erase its tombstones (H4).
            deletedSessionIds.add(sessionId)
            uiOnlySessionIds.remove(sessionId)
            persistSessionSets(commit = true)
            clearRetainedTurn(sessionId)
            App.clearPendingTurn(sessionId)
            appScope.launch {
                val outcome = deleteChatEverywhere(sessionId)
                runCatching {
                    appContext.sendBroadcast(
                        Intent(ACTION_SESSIONS_CHANGED)
                            .setPackage(appContext.packageName)
                            .putExtra(EXTRA_SESSIONS_JSON, "[]")
                    )
                }
                deliverDeleteOutcome(sessionId, outcome)
            }
            return
        }
        // Ownership first, from the stores (ChatSync.canDelete),
        // not the owner cache — but off the main thread (M8: it
        // reads three stores). The destructive steps run on Main
        // only after the check passes. Process scope: activity
        // death mid-check must still deliver an outcome and clear
        // the in-flight entry, or later deletes join a dead wait.
        val appContext = applicationContext
        appScope.launch {
            // Pre-check via canDeleteAsync (pass-5 M12). A thrown
            // check is FAILED, not an ownership refusal.
            val canDelete = runCatching {
                ChatSync(appContext).canDeleteAsync(sessionId)
            }.getOrNull()
            withContext(Dispatchers.Main) {
                when {
                    isDestroyed -> deliverDeleteOutcome(
                        sessionId, DeleteChatOutcome.FAILED,
                    )
                    canDelete == null -> {
                        refreshStoredSessionsAsync()
                        deliverDeleteOutcome(
                            sessionId, DeleteChatOutcome.FAILED,
                        )
                    }
                    !canDelete -> {
                        refreshStoredSessionsAsync()
                        deliverDeleteOutcome(
                            sessionId,
                            DeleteChatOutcome.REFUSED_OWNERSHIP,
                        )
                    }
                    else -> {
                        val started = runCatching {
                            performDeleteSession(sessionId)
                        }.isSuccess
                        if (!started) {
                            deliverDeleteOutcome(
                                sessionId, DeleteChatOutcome.FAILED,
                            )
                        }
                    }
                }
            }
        }
    }

    /** Destructive delete steps, after ownership is proven. */
    private fun performDeleteSession(sessionId: String) {
        // Deny/dismiss any pending tool confirmation for this chat.
        dismissConfirmationFor(sessionId)
        // Clear the queued turn from App's in-memory pending queue
        // and the persisted copy NOW: left in either, the service
        // runs it in full when reached and recreates the deleted
        // chat's workspace/store rows.
        clearRetainedTurn(sessionId)
        App.clearPendingTurn(sessionId)
        cancelledQueuedSessionIds.remove(sessionId)
        // Per-chat STOP (service honours chat_id): running turn
        // cancelled, this chat's queued/deferred jobs dequeued,
        // other chats' work untouched. Sent whether running or
        // merely queued. Engine cancel bites directly too.
        App.cancelActiveEngine(sessionId)
        startAgentService(
            Intent(ACTION_AGENT_STOP)
                .putExtra(EXTRA_SESSION_ID, sessionId)
                .putExtra(EXTRA_CHAT_ID, sessionId)
        )
        if (runningChatId == sessionId) runningChatId = null
        localWorkingChatIds.remove(sessionId)
        localWorkingSinceMs.remove(sessionId)
        failedSendTextBySession.remove(sessionId)
        statusBySession.remove(sessionId)
        if (App.activeCallSessionId == sessionId) {
            // Keep the tombstoned id bound until the service reports
            // the call ended: nulling it falls back to the newly
            // opened chat and spoken replies land there.
            tombstonedCallSessionId = sessionId
            if (callActive) stopCall()
        }
        // Invalidate queued prefs-cache writes for this chat so
        // they cannot recreate messages_<id> after the delete.
        cacheGenerations.merge(sessionId, 1, Int::plus)
        deletedSessionIds.add(sessionId)
        uiOnlySessionIds.remove(sessionId)
        sessions.removeAll { it.id == sessionId }
        cachedStoredSessions =
            cachedStoredSessions.filterNot { it.id == sessionId }
        // Hold the draft until the delete outcome is known: a
        // refused/failed delete must keep chat AND draft. Removing
        // it from persistedDraftIds stops persistDrafts clearing
        // the workspace draft before the outcome.
        noteDraftChanged(sessionId)
        composerDrafts.remove(sessionId)?.let { draft ->
            pendingDeleteDrafts[sessionId] = draft
        }
        synchronized(persistLock) { persistedDraftIds.remove(sessionId) }
        draftSaveJobs.remove(sessionId)?.cancel()
        cachePersistJobs.remove(sessionId)?.forEach { it.cancel() }
        projectPathCache.remove(sessionId)
        // Mode/tool-steps/message-cache/attachments/approval are
        // NOT destroyed yet (M4): a refused/failed outcome must
        // restore the chat whole. deleteChatEverywhere destroys
        // them on a definitive outcome; meanwhile the tombstone
        // gates every read path.
        // Invalidate any queued whole-map draft snapshot taken
        // before the delete (it still holds this chat's draft);
        // rewriting every draft inline was main-thread IO (M8).
        synchronized(persistLock) { draftsSeq.incrementAndGet() }
        // One batched commit, one latch wait (parity UI H5).
        persistDeleteState()
        Prefs.get(this).unsentDraft = ""
        refreshDrawerEmpty()
        appScope.launch {
            deliverDeleteOutcome(
                sessionId, deleteChatEverywhere(sessionId),
            )
        }
        if (currentSessionId == sessionId) {
            currentSessionId = ""
            if (sessions.isEmpty()) newSession()
            else selectSession(sessions.first().id, closeDrawer = false)
        }
        refreshWorkingUi()
    }

    /**
     * Cloud tombstone + workspace/project delete; idempotent, also
     * retried on launch for deletes a kill interrupted. On a
     * definitive outcome the id leaves [deletedSessionIds]: keeping
     * it forever re-deleted (and re-stamped) the chat on every
     * launch, banning any legitimate revive. Only a failed cloud
     * push stays for retry.
     */
    private suspend fun deleteChatEverywhere(
        sessionId: String,
    ): DeleteChatOutcome {
        val appContext = applicationContext
        return withContext(Dispatchers.IO) {
            val outcome = runCatching {
                ChatSync(appContext).deleteChat(sessionId)
            }.getOrNull()
            // Pass-5 H6 split. Failed(retryDelete): nothing local
            // was touched — KEEP the persisted deleted-id and the
            // held draft so the launch retry re-attempts; retiring
            // here silently un-deleted the chat. Failed with
            // localDeleteApplied: local delete landed, only the
            // cloud push failed — retire the UI id and DROP the
            // held draft (never restore into a dead chat).
            if (outcome is ChatSyncOutcome.Failed &&
                outcome.retryDelete
            ) {
                withContext(Dispatchers.Main) {
                    if (!isDestroyed) {
                        // A waiter (side menu) toasts the outcome
                        // itself; only waiter-less retries toast
                        // here, so the user never sees it twice.
                        if (!hasDeleteWaiter(sessionId)) {
                            toast(
                                "The chat couldn't be deleted — it " +
                                    "will be retried when you reopen " +
                                    "the app.",
                            )
                        }
                        refreshStoredSessionsAsync()
                        sideMenu?.refresh()
                    }
                }
                return@withContext DeleteChatOutcome.FAILED
            }
            if (outcome is ChatSyncOutcome.Failed &&
                outcome.localDeleteApplied
            ) {
                if (deletedSessionIds.remove(sessionId)) {
                    persistSessionSets()
                }
                confirmationDeniedSessionIds.remove(sessionId)
                withContext(Dispatchers.Main) {
                    pendingDeleteDrafts.remove(sessionId)
                    approveEditsNextTurn.remove(sessionId)
                    modeBySession.remove(sessionId)
                    toolStepsBySession.remove(sessionId)
                    thinkingBySession.remove(sessionId)
                    messageCache.remove(sessionId)
                    attachmentPicker?.discardChat(sessionId)
                    prefs.edit().remove(messagesKey(sessionId)).apply()
                    persistModes()
                    if (!isDestroyed) {
                        refreshStoredSessionsAsync()
                        sideMenu?.refresh()
                    }
                }
                // Local delete landed: definitive for the user.
                return@withContext DeleteChatOutcome.DELETED
            }
            // Typed ownership refusal (pass-4 C1): touched
            // nothing — retire the UI tombstone, held draft goes
            // back, refresh restores the row.
            if (outcome is ChatSyncOutcome.RefusedOwnership) {
                if (deletedSessionIds.remove(sessionId)) {
                    persistSessionSets()
                }
                confirmationDeniedSessionIds.remove(sessionId)
                withContext(Dispatchers.Main) {
                    pendingDeleteDrafts.remove(sessionId)?.let { draft ->
                        if (!composerDrafts.containsKey(sessionId)) {
                            composerDrafts[sessionId] = draft
                        }
                        synchronized(persistLock) {
                            persistedDraftIds.add(sessionId)
                        }
                        // Persist the restore: memory-only lost the
                        // draft if the process died before reopen.
                        persistDrafts(changedId = sessionId)
                    }
                    if (!isDestroyed) {
                        refreshStoredSessionsAsync()
                        sideMenu?.refresh()
                    }
                }
                return@withContext DeleteChatOutcome.REFUSED_OWNERSHIP
            }
            // Unavailable (signed out / unconfigured / account
            // changed after local delete) and Queued (tombstone
            // push unacknowledged): the cloud copy may still
            // exist, so the UI tombstone stays for launch retry
            // instead of retiring as if definitive (M4).
            val keepTombstone =
                outcome is ChatSyncOutcome.Unavailable ||
                    outcome is ChatSyncOutcome.Queued
            if (outcome == null) {
                // Exception (e.g. corrupt sidecar): nothing is
                // proven deleted. Keep the tombstone for launch
                // retry; do not fall through to local delete.
                return@withContext DeleteChatOutcome.FAILED
            }
            runCatching { PendingTurnStore.clear(appContext, sessionId) }
            // Global turn checkpoint must not offer resume for a
            // deleted chat (agent_turn_checkpoint / cp_* keys).
            runCatching {
                val cp = appContext.getSharedPreferences(
                    "agent_turn_checkpoint", Context.MODE_PRIVATE,
                )
                val prefix = "cp_" + sessionId
                    .replace(Regex("[^A-Za-z0-9_-]"), "_") + "_"
                val editor = cp.edit()
                cp.all.keys.filter { it.startsWith(prefix) }
                    .forEach { editor.remove(it) }
                if (cp.getString("cp_session_id", null) == sessionId) {
                    editor.remove("cp_session_id")
                    editor.remove("cp_turn_id")
                }
                editor.apply()
            }
            // Verify local deletes actually succeeded before the
            // tombstone may retire: a swallowed failure plus a
            // retired tombstone is silent resurrection on the next
            // refresh, with confirmations re-enabled.
            val workspaceOk = runCatching {
                ChatWorkspaceStore(appContext)
                    .deleteWorkspace(sessionId)
            }.getOrDefault(false)
            val sessionOk = runCatching {
                val store = SessionStore(appContext)
                store.deleteSession(sessionId)
                store.getSession(sessionId) == null &&
                    store.deletedAtMs(sessionId) > 0L
            }.getOrDefault(false)
            // Definitive outcome (Failed handled above). A still
            // queued/running job keeps the tombstone (its done/error
            // retries this delete); otherwise locally-verified
            // deletes retire the id so it is never re-deleted on
            // every launch. The held draft is discarded with it.
            val serviceState = AgentWorkService.state.value
            val jobStillPresent =
                (serviceState.running &&
                    serviceState.chatId == sessionId) ||
                    sessionId in serviceState.queuedChatIds ||
                    sessionId in serviceState.deferredChatIds ||
                    sessionId in localWorkingChatIds ||
                    retainedTurnBySession.containsKey(sessionId)
            if (workspaceOk && sessionOk && !keepTombstone) {
                withContext(Dispatchers.Main) {
                    pendingDeleteDrafts.remove(sessionId)
                    // Definitive: now destroy what performDelete
                    // deferred (M4).
                    approveEditsNextTurn.remove(sessionId)
                    modeBySession.remove(sessionId)
                    toolStepsBySession.remove(sessionId)
                    thinkingBySession.remove(sessionId)
                    messageCache.remove(sessionId)
                    attachmentPicker?.discardChat(sessionId)
                    prefs.edit().remove(messagesKey(sessionId)).apply()
                    persistModes()
                }
            }
            if (workspaceOk && sessionOk && !jobStillPresent &&
                !keepTombstone
            ) {
                if (deletedSessionIds.remove(sessionId)) {
                    persistSessionSets()
                }
                confirmationDeniedSessionIds.remove(sessionId)
            }
            if (workspaceOk && sessionOk) {
                DeleteChatOutcome.DELETED
            } else {
                DeleteChatOutcome.FAILED
            }
        }
    }

    private fun onSessionsChanged(intent: Intent) {
        val json = intent.getStringExtra(EXTRA_SESSIONS_JSON) ?: return
        try {
            val array = JSONArray(json)
            // The broadcast list is owner-filtered now
            // (ChatSync.visibleSessions in App) but still capped:
            // merging it as authoritative could yank an open chat
            // beyond the cap. Only refresh metadata of chats we
            // already list; the store refresh below is
            // authoritative for membership.
            var changed = false
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val id = obj.optString("id")
                if (id.isBlank() || id in deletedSessionIds) continue
                val existing = sessions.firstOrNull { it.id == id }
                    ?: continue
                val title = normalizeSessionTitle(
                    obj.optString("title"),
                )
                val updatedAt = obj.optLong(
                    "updated_at", existing.updatedAt,
                )
                if (existing.title != title ||
                    existing.updatedAt != updatedAt
                ) {
                    existing.title = title
                    existing.updatedAt = updatedAt
                    changed = true
                }
            }
            if (changed) {
                sessions.sortByDescending { it.updatedAt }
                saveSessions()
                refreshDrawerEmpty()
                sessions.firstOrNull { it.id == currentSessionId }
                    ?.let { tvTitle.text = it.title }
            }
            refreshStoredSessionsAsync()
        } catch (_: Exception) {
            // ভুল JSON এলে আগের তালিকাই থাকে।
        }
    }

    // ------------------------------------------------------------------ ট্যাব

    private fun bindStarterPromptPill(viewId: Int, promptResId: Int) {
        findViewById<View>(viewId)?.setOnClickListener {
            etComposer.setText(getString(promptResId))
            etComposer.setSelection(etComposer.text.length)
            etComposer.requestFocus()
        }
    }

    private fun pageForTabBarPosition(tabPos: Int): Int = when (tabPos) {
        1 -> lastPreviewSubTab
        2 -> TAB_BROWSER
        else -> TAB_CHAT
    }

    private fun tabBarPositionFor(page: Int): Int? = when (page) {
        TAB_CHAT -> 0
        TAB_PREVIEW, TAB_FILES -> 1
        TAB_BROWSER -> 2
        else -> null
    }

    private fun navigateToPage(page: Int) {
        if (page == TAB_PREVIEW || page == TAB_FILES) {
            lastPreviewSubTab = page
        }
        val barPos = tabBarPositionFor(page)
        if (barPos != null && ::tabLayout.isInitialized) {
            val tab = tabLayout.getTabAt(barPos)
            if (tab != null) {
                if (tabLayout.selectedTabPosition != barPos) {
                    syncingTabBar = true
                    tab.select()
                    syncingTabBar = false
                }
                showTab(page)
                return
            }
        }
        showTab(page)
    }

    private fun updatePreviewFilesToggle(selectedPage: Int) {
        val showFiles = selectedPage == TAB_FILES
        btnPreviewModePreview?.apply {
            setBackgroundResource(
                if (!showFiles) R.drawable.bg_pill_primary else android.R.color.transparent,
            )
            setTextColor(
                ContextCompat.getColor(
                    context,
                    if (!showFiles) R.color.pill_primary_text else R.color.text_secondary,
                ),
            )
        }
        btnPreviewModeFiles?.apply {
            setBackgroundResource(
                if (showFiles) R.drawable.bg_pill_primary else android.R.color.transparent,
            )
            setTextColor(
                ContextCompat.getColor(
                    context,
                    if (showFiles) R.color.pill_primary_text else R.color.text_secondary,
                ),
            )
        }
    }

    private fun setupTabs() {
        val items = listOf(
            R.drawable.ic_nav_chat to getString(R.string.nav_chat),
            R.drawable.ic_nav_preview to getString(R.string.nav_preview),
            R.drawable.ic_nav_browser to getString(R.string.nav_browser),
        )
        items.forEach { (iconRes, label) ->
            tabLayout.addTab(
                tabLayout.newTab()
                    .setIcon(iconRes)
                    .setContentDescription(label),
            )
        }
        tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                if (!syncingTabBar) showTab(pageForTabBarPosition(tab.position))
            }
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) {
                if (!syncingTabBar) showTab(pageForTabBarPosition(tab.position))
            }
        })
        if (currentTab == TAB_PREVIEW || currentTab == TAB_FILES) {
            lastPreviewSubTab = currentTab
        }
        val initialBarPos = tabBarPositionFor(currentTab)
        if (initialBarPos != null) {
            syncingTabBar = true
            tabLayout.getTabAt(initialBarPos)?.select()
            syncingTabBar = false
        }
        if (lastShownTab != currentTab) showTab(currentTab)
    }

    /**
     * Wiring auto-surface hook (first browse_navigate of a turn):
     * show the compact browser card over the chat — never yank
     * the user to the Browser tab, out of Keys/Connectors/another
     * tab, or while backgrounded. The full tab opens only from
     * the card's Open browser button. Returns whether the card
     * was (or the browser tab already is) showing, so Wiring
     * latches its once-per-turn flag only on a real surface.
     */
    private fun surfaceBrowserTabForAgent(): Boolean {
        if (isFinishing || isDestroyed ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        ) {
            return false
        }
        if (currentTab == TAB_BROWSER) return true
        if (currentTab != TAB_CHAT) return false
        // The live-call panel covers the chat: a card under it
        // would only surface stale after the call.
        if (callPanel?.isShowing == true) return false
        runOnUiThread {
            // Re-check on the main thread: the user may have moved
            // (or the activity left the foreground) since the check.
            if (isFinishing || isDestroyed ||
                !lifecycle.currentState.isAtLeast(
                    Lifecycle.State.RESUMED,
                ) || currentTab != TAB_CHAT ||
                callPanel?.isShowing == true
            ) {
                return@runOnUiThread
            }
            showBrowserCard()
        }
        return true
    }

    /** Bind the in-chat browser card and its buttons. */
    private fun setupBrowserCard() {
        browserCard = findViewById(R.id.browserCard)
        tvBrowserCardStatus = findViewById(R.id.tvBrowserCardStatus)
        tvBrowserCardTitle = findViewById(R.id.tvBrowserCardTitle)
        tvBrowserCardUrl = findViewById(R.id.tvBrowserCardUrl)
        btnBrowserCardTakeOver = findViewById(R.id.btnBrowserCardTakeOver)
        findViewById<Button>(R.id.btnBrowserCardOpen)
            .setOnClickListener {
                // Full Browser tab (existing WebView/controller/
                // cursor/takeover). Flag first so system Back
                // returns to the chat the card was tapped from;
                // showTab keeps it for TAB_BROWSER and clears it
                // on any manual move off that tab.
                browserAutoSurfaced = true
                navigateToPage(TAB_BROWSER)
            }
        btnBrowserCardTakeOver?.setOnClickListener {
            toggleBrowserCardTakeover()
        }
        findViewById<ImageButton>(R.id.btnBrowserCardClose)
            .setOnClickListener {
                // Hide the card only: browsing continues, and the
                // next agent surface shows the card again.
                browserCard?.visibility = View.GONE
                stopBrowserCardRefresh()
            }
    }

    private fun showBrowserCard() {
        browserCard?.visibility = View.VISIBLE
        refreshBrowserCard()
        startBrowserCardRefresh()
    }

    /** Restart the card refresh if it is up on the chat tab:
     *  one immediate tick (repaint), which then reposts only
     *  while the agent is working — idle/paused cards repaint
     *  once and stop. */
    private fun startBrowserCardRefresh() {
        browserCardHandler.removeCallbacks(browserCardTick)
        if (isFinishing || isDestroyed ||
            currentTab != TAB_CHAT ||
            browserCard?.visibility != View.VISIBLE
        ) {
            return
        }
        browserCardHandler.post(browserCardTick)
    }

    private fun stopBrowserCardRefresh() {
        browserCardHandler.removeCallbacks(browserCardTick)
    }

    /** Paint title/url/status/takeover label from the controller. */
    private fun refreshBrowserCard() {
        val controller = registeredBrowserController
        val url = controller?.currentUrl
            ?.takeIf { it.isNotBlank() && it != "about:blank" }
        val title = controller?.currentTitle?.takeIf { it.isNotBlank() }
        val paused = controller?.paused == true
        setCardText(
            tvBrowserCardStatus,
            getString(
                when {
                    paused -> R.string.browser_card_paused
                    // Turn over: neutral, never "browsing"/"opening".
                    !agentWorking -> R.string.browser_card_idle
                    url == null -> R.string.browser_card_opening
                    else -> R.string.browser_card_browsing
                },
            ),
        )
        setCardText(
            tvBrowserCardTitle,
            title ?: url ?: getString(
                if (agentWorking) {
                    R.string.browser_card_opening
                } else {
                    R.string.browser_card_idle
                },
            ),
        )
        // URL line only when it adds to the title line.
        val urlLine = url?.takeIf { title != null && it != title }
        tvBrowserCardUrl?.visibility =
            if (urlLine == null) View.GONE else View.VISIBLE
        setCardText(tvBrowserCardUrl, urlLine.orEmpty())
        setCardText(
            btnBrowserCardTakeOver,
            getString(
                if (paused) {
                    R.string.browser_card_give_back
                } else {
                    R.string.browser_take_over
                },
            ),
        )
    }

    private fun setCardText(view: TextView?, text: String) {
        if (view != null && view.text?.toString() != text) {
            view.text = text
        }
    }

    /**
     * Card Take over/Give back: same controller pause the Browser
     * tab toggle uses. setPaused fires the fragment's
     * onPausedChanged, which persists the state and re-syncs the
     * tab's own toggle/note, so no fragment change is needed.
     */
    private fun toggleBrowserCardTakeover() {
        if (registeredBrowserController == null) {
            // No controller yet: host the fragment without
            // switching tabs — it is already eager-hosted in
            // onCreate, so this only covers the not-yet-hosted
            // case — then toggle. (During an account rehost the
            // registered controller stays null on purpose and the
            // tap is a no-op rather than pausing the old account.)
            hostTabFragment(TAB_BROWSER)
        }
        val controller = registeredBrowserController ?: run {
            refreshBrowserCard()
            return
        }
        controller.setPaused(!controller.paused)
        refreshBrowserCard()
    }

    /** Hide the IME and drop composer focus (tab/drawer leave). */
    private fun hideComposerKeyboard() {
        if (!::etComposer.isInitialized) return
        etComposer.clearFocus()
        val imm = getSystemService(
            android.view.inputmethod.InputMethodManager::class.java,
        )
        imm?.hideSoftInputFromWindow(etComposer.windowToken, 0)
    }

    private fun showTab(position: Int) {
        if (position != currentTab && position != TAB_KEYS &&
            position != TAB_CONNECTORS) AdManager.onTabSwitch(this)
        if (position != TAB_BROWSER) browserAutoSurfaced = false
        val previousTab = currentTab
        currentTab = position
        lastShownTab = position
        prefs.edit().putInt(KEY_LAST_TAB, position).apply()
        // Leaving the Keys tab after adding keys: one health check.
        if (previousTab == TAB_KEYS && position != TAB_KEYS) {
            checkKeyCountForHealth()
        }
        Prefs.get(this).lastTab = when (position) {
            TAB_PREVIEW -> Prefs.TAB_PREVIEW
            TAB_FILES -> Prefs.TAB_ARTIFACTS
            TAB_BROWSER -> Prefs.TAB_BROWSER
            else -> Prefs.TAB_CHAT
        }
        val pages = mapOf(
            TAB_CHAT to R.id.pageChat,
            TAB_PREVIEW to R.id.containerPreview,
            TAB_FILES to R.id.pageFiles,
            TAB_BROWSER to R.id.pageBrowser,
            TAB_KEYS to R.id.pageKeys,
            TAB_CONNECTORS to R.id.pageConnectors,
        )
        pages.forEach { (tab, viewId) ->
            findViewById<View>(viewId).visibility =
                if (tab == position) View.VISIBLE else View.GONE
        }
        // Browser card lives in pageChat: its refresh runs only
        // while the chat tab shows. Returning to chat with the
        // card still up (e.g. Back from Open browser) restarts it
        // with an immediate repaint — looping only while the
        // agent works; idle/paused repaint once (syncing a pause
        // toggled in the Browser tab) and stop.
        if (position == TAB_CHAT) {
            startBrowserCardRefresh()
        } else {
            stopBrowserCardRefresh()
        }
        val isSettingsPage = position == TAB_KEYS || position == TAB_CONNECTORS
        val isPreviewFamily = position == TAB_PREVIEW || position == TAB_FILES
        if (isPreviewFamily) {
            lastPreviewSubTab = position
        }
        tabLayout.visibility = if (isSettingsPage) View.GONE else View.VISIBLE
        settingsSubpageHeader?.visibility = if (isSettingsPage) View.VISIBLE else View.GONE
        if (isSettingsPage) {
            tvSettingsSubpageTitle?.text = when (position) {
                TAB_KEYS -> getString(R.string.keys_title)
                TAB_CONNECTORS -> getString(R.string.nav_connectors)
                else -> getString(R.string.settings)
            }
        }
        previewFilesHeader?.visibility = if (isPreviewFamily) View.VISIBLE else View.GONE
        if (isPreviewFamily) {
            updatePreviewFilesToggle(position)
        }
        val chatOnly = if (position == TAB_CHAT) View.VISIBLE else View.GONE
        findViewById<View>(R.id.modeScroll)?.visibility = View.GONE
        findViewById<View>(R.id.composerRow).visibility = chatOnly
        // No ads next to API-key / connector entry screens.
        AdManager.setBannerAllowed(
            findViewById(R.id.adContainer),
            position != TAB_KEYS && position != TAB_CONNECTORS,
        )
        // Attachment chips belong to the composer: chat tab only, and
        // only while something is actually attached (picker decides).
        attachmentPicker?.setChatVisible(position == TAB_CHAT)
        hostTabFragment(position)
        // Keys panel visibility (FLAG_SECURE / observers): tell the
        // hosted fragment on select AND leave. After hosting, so a
        // first-select fragment exists to receive it.
        supportFragmentManager.findFragmentById(R.id.containerKeys)
            ?.let { fragment ->
                KeysUi.setKeysPanelVisible(
                    fragment, position == TAB_KEYS,
                )
            }
        // A hidden preview must not keep running generated JS.
        previewFragment?.setPreviewVisible(position == TAB_PREVIEW)
        // Same for the browser: pause page + popups off-tab,
        // resume on return (after hosting, so a first-select
        // fragment exists to receive it).
        browserFragment?.setBrowserVisible(position == TAB_BROWSER)
        // Leaving Chat: keyboard + composer focus must not linger
        // over the next tab.
        if (position != TAB_CHAT) hideComposerKeyboard()
        publishForegroundChat()
    }

    /**
     * The current chat's project folder — the exact root Wiring gives
     * the agent's file tools for this session, so preview/files and
     * the agent always agree. Null only before a session exists.
     */
    /** Cached path if resolved; synchronous resolve only on the
     *  attachment-send tap, where the copy needs the folder now. */
    private fun currentProjectPath(): String? {
        if (currentSessionId.isBlank()) return null
        projectPathCache[currentSessionId]?.let { return it }
        val path = runCatching {
            ProjectFiles.forProject(this, currentSessionId).root.absolutePath
        }.getOrNull()
        if (path != null) projectPathCache[currentSessionId] = path
        return path
    }

    private fun filesFragment(): FilesFragment? =
        supportFragmentManager.findFragmentById(R.id.containerFiles)
            as? FilesFragment

    /** ট্যাবের ফ্র্যাগমেন্ট প্রথমবার খোলার সময় বসে (lazy)। */
    private fun hostTabFragment(position: Int) {
        if (position == TAB_CHAT || position in hostedTabs) {
            if (position == TAB_PREVIEW) previewFragment?.refresh()
            if (position == TAB_FILES) refreshFilesFragment()
            if (position == TAB_BROWSER) {
                if (currentUid() != browserUid) {
                    rehostBrowserIfUidChanged()
                } else {
                    browserFragment?.let { fragment ->
                        fragment.controller?.let {
                            registerBrowserController(it, fragment)
                        }
                    }
                }
            }
            return
        }
        // Mark hosted only on success: a failed reflective host must
        // retry next time, not latch the placeholder for life.
        val hosted = when (position) {
            TAB_PREVIEW -> {
                val fragment = PreviewFragment.newInstance(
                    projectPathCache[currentSessionId],
                )
                wirePreviewFix(fragment)
                previewFragment = fragment
                attachPreviewFixListener(fragment)
                supportFragmentManager.beginTransaction()
                    .replace(R.id.containerPreview, fragment)
                    .commitNowAllowingStateLoss()
                true
            }
            TAB_FILES -> {
                // Direct (not reflective): it needs this chat's project
                // path, which a no-arg reflective instance cannot get —
                // it fell back to the first project folder instead.
                val fragment = FilesFragment.newInstance(
                    projectPathCache[currentSessionId],
                )
                supportFragmentManager.beginTransaction()
                    .replace(R.id.containerFiles, fragment)
                    .commitNowAllowingStateLoss()
                findViewById<View>(R.id.tvFilesPlaceholder).visibility =
                    View.GONE
                true
            }
            TAB_BROWSER -> {
                // Direct (not reflective): Wiring needs the fragment's
                // BrowserController for the agent's browse_* tools.
                // Cookie vault keyed by the signed-in uid, never a
                // shared hardcoded "local" for every account.
                browserUid = currentUid()
                browserSessionId = null
                browserProfileName = null
                browserProfileOwnerUid = null
                val fragment = BrowserFragment.newInstance(uid = browserUid)
                fragment.onSwitchAccountsRequested = { showFeaturesAccounts() }
                browserFragment = fragment
                supportFragmentManager.beginTransaction()
                    .replace(R.id.containerBrowser, fragment)
                    .commitNowAllowingStateLoss()
                findViewById<View>(R.id.tvBrowserPlaceholder).visibility =
                    View.GONE
                observeBrowserController(fragment)
                fragment.controller?.let {
                    registerBrowserController(it, fragment)
                }
                true
            }
            TAB_KEYS -> hostReflective(
                containerId = R.id.containerKeys,
                placeholderId = R.id.tvKeysPlaceholder,
                candidates = listOf(
                    "com.farid.websitebuilder.keys.KeysFragment",
                ),
            )
            TAB_CONNECTORS -> hostReflective(
                containerId = R.id.containerConnectors,
                placeholderId = R.id.tvConnectorsPlaceholder,
                candidates = listOf(
                    "com.farid.websitebuilder.connectors.ConnectorsFragment",
                ),
            )
            else -> false
        }
        if (hosted) hostedTabs.add(position)
    }

    /**
     * Single registration gate: only the current fragment, keyed
     * to the currently signed-in uid, with no rehost in flight.
     * onStart / view-lifecycle / tab-host callbacks for the old
     * account's fragment must never re-register its controller
     * during or after an account switch.
     */
    private fun registerBrowserController(
        controller: com.farid.websitebuilder.browser.BrowserController,
        fragment: BrowserFragment,
    ) {
        if (browserRehostInFlight) return
        if (fragment !== browserFragment) return
        val fragmentUid = fragment.arguments
            ?.getString(BrowserFragment.ARG_UID)
            ?.takeIf { it.isNotBlank() } ?: "local"
        val ownerMatches = if (browserProfileName != null) {
            browserProfileOwnerUid == currentUid()
        } else {
            fragmentUid == currentUid()
        }
        if (!ownerMatches || fragmentUid != browserUid) {
            return
        }
        if (registeredBrowserController === controller) return
        registeredBrowserController?.let { Wiring.unregisterBrowser(it) }
        registeredBrowserController = controller
        Wiring.registerBrowser(controller)
    }

    /** Register/unregister the agent browser controller with the
     *  fragment's view lifecycle, not a one-shot post: a recreated
     *  view gets a new controller and Wiring must follow it. */
    private fun observeBrowserController(fragment: BrowserFragment) {
        fragment.viewLifecycleOwnerLiveData.observe(this) { owner ->
            if (owner != null) {
                fragment.controller?.let {
                    registerBrowserController(it, fragment)
                }
            } else if (fragment === browserFragment) {
                registeredBrowserController?.let {
                    Wiring.unregisterBrowser(it)
                }
                registeredBrowserController = null
            }
        }
    }

    /** Account changed: clear runtime jar + persistent WebView
     *  storage, await that, then re-host under the new uid's vault.
     *  Replacing immediately raced the old fragment's destroy-
     *  harvest against the new account's restore. */
    private fun rehostBrowserIfUidChanged() {
        val uid = currentUid()
        val sameOwner = if (browserProfileName != null) {
            browserProfileOwnerUid == uid
        } else {
            uid == browserUid
        }
        if (sameOwner && browserFragment != null &&
            !browserRehostInFlight
        ) {
            return
        }
        browserSessionId = null
        browserProfileName = null
        browserProfileOwnerUid = null
        browserUid = uid
        browserRehostInFlight = true
        // Uid-token guard: a second switch during prepare bumps the
        // generation, so the stale rehost never replaces mid-prepare.
        val generation = ++browserRehostGeneration
        registeredBrowserController?.let { Wiring.unregisterBrowser(it) }
        registeredBrowserController = null
        val appContext = applicationContext
        appScope.launch {
            // Serialised process-wide: a second switch (A->B->C, or
            // sign-out then immediate sign-in, or a recreated
            // instance) waits for the first prepare+replace instead
            // of prepare returning early on its idempotent flag
            // while the first clear is still wiping storage/jar and
            // the new fragment claims a generation over it.
            browserRehostMutex.withLock {
                // Resolve the old fragment inside the lock: an
                // earlier queued rehost may have replaced it.
                val oldFragment = browserFragment
                // Sequenced (browser H1/H2): harvest + storage/jar
                // clear of the OLD account fully completes before
                // the new fragment can claim a jar generation.
                if (oldFragment != null) {
                    runCatching { oldFragment.prepareForAccountSwitch() }
                } else {
                    runCatching {
                        BrowserFragment.clearProfileStorageAndJar(appContext)
                    }
                }
                // Cancelled switch: generation/uid reverted and the
                // host keeps the prepared fragment — resume it
                // instead of leaving its jar CLOSED forever. Still
                // under the rehost mutex, so a queued rehost
                // re-prepares after, never races the restore.
                val switchCancelled =
                    generation != browserRehostGeneration ||
                        uid != browserUid
                if (switchCancelled && oldFragment != null &&
                    oldFragment === browserFragment &&
                    currentUid() == (oldFragment.arguments
                        ?.getString(BrowserFragment.ARG_UID)
                        ?.takeIf { it.isNotBlank() } ?: "local")
                ) {
                    val resumed = runCatching {
                        oldFragment.resumeAfterCancelledSwitch()
                    }.getOrDefault(false)
                    if (!resumed) {
                        withContext(Dispatchers.Main) {
                            if (!isDestroyed) {
                                toast(
                                    "The browser couldn't be restored — " +
                                        "reopen the app.",
                                )
                            }
                        }
                    }
                }
                withContext(Dispatchers.Main) {
                    if (generation == browserRehostGeneration) {
                        browserRehostInFlight = false
                    }
                    if (isDestroyed ||
                        generation != browserRehostGeneration ||
                        uid != browserUid
                    ) {
                        return@withContext
                    }
                    // Browser tab never hosted: nothing to replace;
                    // the tab host creates it under browserUid.
                    if (oldFragment == null) return@withContext
                    val fragment = BrowserFragment.newInstance(uid = uid)
                    fragment.onSwitchAccountsRequested = { showFeaturesAccounts() }
                    browserFragment = fragment
                    hostedTabs.add(TAB_BROWSER)
                    supportFragmentManager.beginTransaction()
                        .replace(R.id.containerBrowser, fragment)
                        .commitNowAllowingStateLoss()
                    observeBrowserController(fragment)
                    fragment.controller?.let {
                        registerBrowserController(it, fragment)
                    }
                    fragment.setBrowserVisible(
                        currentTab == TAB_BROWSER,
                    )
                }
            }
        }
    }

    /**
     * After recreation FragmentManager restores tab fragments into
     * their containers, but [hostedTabs]/[previewFragment]/
     * [browserFragment] start empty — without this, opening a tab
     * would replace the restored fragment (losing its state) and
     * preview-refresh broadcasts would go nowhere.
     */
    private fun restoreHostedFragments() {
        val containers = mapOf(
            TAB_PREVIEW to R.id.containerPreview,
            TAB_FILES to R.id.containerFiles,
            TAB_BROWSER to R.id.containerBrowser,
            TAB_KEYS to R.id.containerKeys,
            TAB_CONNECTORS to R.id.containerConnectors,
        )
        val placeholders = mapOf(
            TAB_FILES to R.id.tvFilesPlaceholder,
            TAB_BROWSER to R.id.tvBrowserPlaceholder,
            TAB_KEYS to R.id.tvKeysPlaceholder,
            TAB_CONNECTORS to R.id.tvConnectorsPlaceholder,
        )
        for ((tab, containerId) in containers) {
            val fragment = supportFragmentManager.findFragmentById(containerId)
                ?: continue
            hostedTabs.add(tab)
            // The placeholder sits above the container in the layout;
            // a restored fragment must not stay covered by it.
            placeholders[tab]?.let {
                findViewById<View>(it).visibility = View.GONE
            }
            when (fragment) {
                is PreviewFragment -> {
                    previewFragment = fragment
                    attachPreviewFixListener(fragment)
                    wirePreviewFix(fragment)
                }
                is BrowserFragment -> {
                    browserFragment = fragment
                    browserUid = fragment.arguments
                        ?.getString(BrowserFragment.ARG_UID)
                        ?.takeIf { it.isNotBlank() } ?: "local"
                    browserProfileName = fragment.arguments
                        ?.getString(BrowserFragment.ARG_PROFILE_NAME)
                        ?.takeIf { it.isNotBlank() }
                    if (browserProfileName != null) {
                        browserProfileOwnerUid = currentUid()
                        browserSessionId = FeaturesUi.findSessionIdByProfile(
                            this,
                            browserProfileName!!,
                        )
                    }
                    fragment.onSwitchAccountsRequested = { showFeaturesAccounts() }
                    findViewById<View>(R.id.tvBrowserPlaceholder).visibility =
                        View.GONE
                    observeBrowserController(fragment)
                }
            }
        }
    }

    private fun attachPreviewFixListener(fragment: PreviewFragment) {
        fragment.onFixWithAssistantListener = { promptText, imageDataUrl ->
            navigateToPage(TAB_CHAT)
            val images = listOfNotNull(imageDataUrl)
            val note = if (images.isNotEmpty()) {
                "\n\n🖼 Preview screenshot & logs attached"
            } else {
                "\n\n🩺 Preview logs attached"
            }
            sendUserText(
                raw = promptText,
                attachmentDisplayNote = note,
                imageDataUrls = images,
            )
        }
    }

    private fun setupBackPress() {
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    when {
                        drawer.isDrawerOpen(Gravity.START) ->
                            drawer.closeDrawer(Gravity.START)
                        // Opened from the in-chat browser card:
                        // Back is the way back to the chat it came
                        // from (web history stays on the browser
                        // toolbar).
                        currentTab == TAB_BROWSER &&
                            browserAutoSurfaced -> {
                            browserAutoSurfaced = false
                            navigateToPage(TAB_CHAT)
                        }
                        currentTab == TAB_BROWSER &&
                            browserFragment?.handleBackPressed() == true -> Unit
                        currentTab != TAB_CHAT ->
                            navigateToPage(TAB_CHAT)
                        else -> {
                            isEnabled = false
                            onBackPressedDispatcher.onBackPressed()
                            isEnabled = true
                        }
                    }
                }
            },
        )
    }

    /** Files tab is hosted reflectively; refresh it by container lookup
     *  so agent-written files appear without a manual refresh tap. */
    private fun refreshFilesFragment() {
        filesFragment()?.refresh()
    }

    private fun hostReflective(
        containerId: Int,
        placeholderId: Int,
        candidates: List<String>,
    ): Boolean {
        for (className in candidates) {
            try {
                val instance = Class.forName(className)
                    .getDeclaredConstructor()
                    .newInstance()
                if (instance is Fragment) {
                    supportFragmentManager.beginTransaction()
                        .replace(containerId, instance)
                        .commitNowAllowingStateLoss()
                    findViewById<View>(placeholderId).visibility = View.GONE
                    return true
                }
            } catch (_: Exception) {
                // এই নামে ফ্র্যাগমেন্ট নেই — পরেরটা দেখি, শেষে প্লেসহোল্ডার থাকে।
            }
        }
        return false
    }

    // ------------------------------------------------------------------ মোড + কম্পোজার

    /** Mode string -> Prefs.agentMode (live call reads that one). */
    private fun syncAgentModePref() {
        Prefs.get(this).agentMode = when (currentMode) {
            MODE_GENERAL -> AgentMode.GENERAL
            MODE_IMAGE -> AgentMode.IMAGE
            MODE_SEARCH -> AgentMode.SEARCH
            else -> AgentMode.CODER
        }
    }

    private fun restoreModeForSession(sessionId: String) {
        // A chat that never chose a mode defaults to coder; it does
        // not silently inherit whichever mode another chat toggled.
        currentMode = modeBySession[sessionId] ?: MODE_CODER
        syncAgentModePref()
        paintModes?.invoke()
    }

    private fun setupModes() {
        currentMode = modeBySession[currentSessionId] ?: MODE_CODER
        syncAgentModePref()
        val btnModePicker = findViewById<View>(R.id.btnModePicker)
        val tvModePickerLabel = findViewById<TextView>(R.id.tvModePickerLabel)
        val buttons = listOfNotNull(
            findViewById<Button>(R.id.btnModeCoder),
            findViewById<Button>(R.id.btnModeGeneral),
            findViewById<Button>(R.id.btnModeImage),
            findViewById<Button>(R.id.btnModeSearch),
        )
        fun modeLabel(mode: String): String = when (mode) {
            MODE_CODER -> getString(R.string.mode_default_short)
            MODE_GENERAL -> getString(R.string.mode_general)
            MODE_IMAGE -> getString(R.string.mode_image)
            MODE_SEARCH -> getString(R.string.mode_search)
            else -> getString(R.string.mode_default_short)
        }
        fun paint() {
            buttons.forEach { button ->
                val selected = button.tag == currentMode
                button.alpha = 1f
                button.isSelected = selected
            }
            val label = modeLabel(currentMode)
            tvModePickerLabel?.text = label
            btnModePicker?.contentDescription = "Mode: $label. Tap to change"
            etComposer.hint = getString(
                when (currentMode) {
                    MODE_IMAGE -> R.string.composer_hint_image
                    MODE_SEARCH -> R.string.composer_hint_search
                    else -> R.string.composer_hint_aistudio
                }
            )
        }
        fun applyMode(mode: String) {
            currentMode = mode
            if (currentSessionId.isNotBlank()) {
                modeBySession[currentSessionId] = currentMode
                persistModes()
            }
            syncAgentModePref()
            paint()
        }
        btnModePicker?.setOnClickListener { anchor ->
            val popup = PopupMenu(this@MainActivity, anchor)
            val entries = listOf(
                MODE_CODER to getString(R.string.mode_coder),
                MODE_GENERAL to getString(R.string.mode_general),
                MODE_IMAGE to getString(R.string.mode_image),
                MODE_SEARCH to getString(R.string.mode_search),
            )
            entries.forEachIndexed { idx, (_, title) ->
                popup.menu.add(0, idx, idx, title)
            }
            popup.setOnMenuItemClickListener { item ->
                entries.getOrNull(item.itemId)?.let { (mode, _) ->
                    applyMode(mode)
                }
                true
            }
            popup.show()
        }
        buttons.forEach { button ->
            button.setOnClickListener {
                applyMode(button.tag as String)
            }
        }
        paintModes = { paint() }
        paint()
    }

    private fun setupComposer() {
        // Legacy unbound draft: its chat is unprovable, so bind it
        // only when exactly one chat exists; otherwise drop it
        // rather than landing one chat's text in another.
        val legacyDraft = Prefs.get(this).unsentDraft
        if (legacyDraft.isNotEmpty()) {
            if (sessions.size == 1 &&
                currentSessionId.isNotBlank() &&
                composerDrafts[currentSessionId].isNullOrEmpty()
            ) {
                composerDrafts[currentSessionId] = legacyDraft
                persistDrafts(changedId = currentSessionId)
            }
            Prefs.get(this).unsentDraft = ""
        }
        composerDrafts[currentSessionId]?.takeIf { it.isNotEmpty() }
            ?.let { draft ->
                etComposer.setText(draft)
                etComposer.setSelection(draft.length)
            }
        // Persist the open chat's draft as it is typed (debounced),
        // not only in onPause: a kill mid-typing loses nothing.
        etComposer.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(
                text: CharSequence?, start: Int, count: Int, after: Int,
            ) = Unit
            override fun onTextChanged(
                text: CharSequence?, start: Int, before: Int, count: Int,
            ) = Unit
            override fun afterTextChanged(editable: Editable?) {
                val sessionId = currentSessionId
                if (sessionId.isBlank() ||
                    sessionId in deletedSessionIds
                ) {
                    return
                }
                val value = editable?.toString().orEmpty()
                noteDraftChanged(sessionId)
                if (value.isEmpty()) composerDrafts.remove(sessionId)
                else composerDrafts[sessionId] = value
                // Per-session debounce: typing in chat B must not
                // cancel chat A's pending draft save.
                draftSaveJobs.remove(sessionId)?.cancel()
                draftSaveJobs[sessionId] = lifecycleScope.launch {
                    delay(400)
                    persistDrafts(changedId = sessionId)
                }
            }
        })
        // "+" ছবি/ফাইল: permission-free system pickers, chips above the
        // composer (AttachmentPicker owns picking, guards and copying
        // into this chat's project folder on send).
        attachmentPicker = AttachmentPicker(
            activity = this,
            chipRow = findViewById(R.id.attachmentRow),
            chipScroll = findViewById(R.id.attachmentScroll),
            onToast = { toast(it) },
        )
        // Chips belong to a chat from the start; selectSession keeps
        // the binding in step on every switch after this.
        attachmentPicker?.switchChat(currentSessionId)
        findViewById<Button>(R.id.btnAttach).setOnClickListener {
            attachmentPicker?.showChooser()
        }
        btnSend.setOnClickListener {
            if (agentWorking) {
                val target = currentSessionId
                if (runningChatId != target) {
                    // Queued only: per-chat STOP dequeues only this
                    // chat's queued/deferred jobs; the running chat
                    // and other queued jobs are untouched. Clear
                    // every stashed turn for the chat too, so the
                    // service cannot run it when reached.
                    localWorkingChatIds.remove(target)
                    localWorkingSinceMs.remove(target)
                    dismissConfirmationFor(target)
                    val wasPreAuthorized =
                        retainedTurnBySession[target]
                            ?.preAuthorizedEdits == true
                    clearRetainedTurn(target)
                    App.clearPendingTurn(target)
                    val stopSent = startAgentService(
                        Intent(ACTION_AGENT_STOP)
                            .putExtra(EXTRA_SESSION_ID, target)
                            .putExtra(EXTRA_CHAT_ID, target)
                    )
                    if (wasPreAuthorized) {
                        approveEditsNextTurn.add(target)
                    }
                    cancelledQueuedSessionIds.add(target)
                    statusBySession[target] = "Queued job cancelled"
                    markThinkingFinished(target, cancelled = true)
                    refreshWorkingUi()
                    toast(
                        if (stopSent) {
                            "The queued job was cancelled."
                        } else {
                            // Stash is cleared, so the queued job
                            // fails honestly when reached; say the
                            // STOP itself did not get through (M2).
                            "The cancel request didn't get through — the text " +
                                "has been removed, so the job won't run."
                        },
                    )
                    return@setOnClickListener
                }
                // Stop only the open chat's turn, and only flip the
                // UI when the service state confirms it stopped
                // (StateFlow will not re-emit an unchanged running).
                // Record the confirmation denial only after STOP is
                // accepted: a failed stop must not deny the still-
                // running turn's next tool as if the user refused.
                val stopJobId = AgentWorkService.state.value.jobId
                // Direct engine cancel as well as the service STOP:
                // Stop must bite even if service state lags.
                App.cancelActiveEngine(target, EngineKind.TYPED)
                val sent = startAgentService(
                    Intent(ACTION_AGENT_STOP)
                        .putExtra(EXTRA_SESSION_ID, target)
                        .putExtra(EXTRA_CHAT_ID, target)
                )
                if (!sent) {
                    toast("Couldn't stop it — try again.")
                    refreshWorkingUi()
                } else {
                    dismissConfirmationFor(target)
                    tvStatus.text = "Stopping…"
                    lifecycleScope.launch {
                        delay(4_000)
                        val state = AgentWorkService.state.value
                        if (!isDestroyed && state.running &&
                            state.chatId == target &&
                            state.jobId == stopJobId
                        ) {
                            toast("Couldn't stop it — the job is still running.")
                            refreshWorkingUi()
                        }
                    }
                }
            } else {
                val text = etComposer.text.toString()
                val picker = attachmentPicker
                if (picker?.isImportingCurrentChat == true) {
                    toast("Please wait — the file is being prepared.")
                } else if (picker == null || !picker.hasPending) {
                    if (text.isBlank()) return@setOnClickListener
                    etComposer.text.clear()
                    sendUserText(text)
                } else {
                    // Snapshot-and-clear at tap: text typed during
                    // the copy is a separate draft, never a duplicate
                    // of the sent text. On any failure the snapshot
                    // is restored (composer or that chat's draft).
                    val sendSessionId = currentSessionId
                    etComposer.text.clear()
                    composerDrafts.remove(sendSessionId)
                    persistDrafts(changedId = sendSessionId)
                    picker.prepareForSend(
                        projectRoot = currentProjectPath()?.let { File(it) },
                        onReady = { promptNote, displayNote, attachments ->
                            when {
                                sendSessionId in deletedSessionIds -> {
                                    // Deleted mid-copy: surface the
                                    // text without clobbering the
                                    // now-open chat's draft.
                                    restoreComposerText(
                                        sendSessionId, text,
                                    )
                                    toast(
                                        "The chat was deleted — " +
                                            "your text is kept."
                                    )
                                }
                                sendSessionId != currentSessionId -> {
                                    // Switched chats during the copy:
                                    // files went to the original
                                    // chat's project, so the prompt
                                    // must not land in this chat.
                                    picker.restorePending(
                                        sendSessionId, attachments,
                                    )
                                    restoreComposerText(
                                        sendSessionId, text,
                                    )
                                    toast(
                                        "The chat changed — your text and files " +
                                            "are kept in the previous chat."
                                    )
                                }
                                sendSessionId in localWorkingChatIds ||
                                    runningChatId == sendSessionId -> {
                                    picker.restorePending(
                                        sendSessionId, attachments,
                                    )
                                    restoreComposerText(
                                        sendSessionId, text,
                                    )
                                    toast(
                                        "Send again after the current job finishes."
                                    )
                                }
                                else -> sendUserText(
                                    text, promptNote, displayNote,
                                )
                            }
                        },
                        onError = { message ->
                            restoreComposerText(sendSessionId, text)
                            toast(message)
                        },
                    )
                }
            }
        }
        findViewById<Button>(R.id.btnMic).setOnClickListener { startVoiceInput() }
    }

    /** Put a failed send's text back: composer if that chat is open
     *  and empty, else that chat's persisted draft. */
    private fun restoreComposerText(sessionId: String, text: String) {
        if (text.isBlank()) return
        fun appended(existing: String): String = when {
            existing.isBlank() -> text
            existing.trim() == text.trim() -> existing
            else -> existing.trimEnd() + "\n" + text
        }
        if (sessionId == currentSessionId) {
            val merged = appended(etComposer.text.toString())
            etComposer.setText(merged)
            etComposer.setSelection(merged.length)
        } else if (sessionId !in deletedSessionIds) {
            // Append to that chat's draft, never overwrite it.
            composerDrafts[sessionId] =
                appended(composerDrafts[sessionId].orEmpty())
            persistDrafts(changedId = sessionId)
        } else {
            // Deleted chat: keep the text recoverable in the open
            // composer (appended, not dropped when non-blank).
            val merged = appended(etComposer.text.toString())
            etComposer.setText(merged)
            etComposer.setSelection(merged.length)
        }
    }

    // voiceSessionId / callRequestSessionId: companion (M6) — a
    // permission/dictation result delivered to a recreated instance
    // must still bind to the requesting chat.

    private val voiceLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val spoken = result.data
            ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            ?.firstOrNull()
            .orEmpty()
        if (spoken.isBlank()) return@registerForActivityResult
        // Bind to the chat that launched the recogniser, not
        // whichever chat happens to be open on return.
        if (voiceSessionId == currentSessionId) {
            val existing = etComposer.text.toString().trim()
            etComposer.setText(
                if (existing.isEmpty()) spoken else "$existing $spoken",
            )
            etComposer.setSelection(etComposer.text.length)
        } else if (voiceSessionId.isNotBlank() &&
            voiceSessionId !in deletedSessionIds
        ) {
            val existing = composerDrafts[voiceSessionId].orEmpty()
            composerDrafts[voiceSessionId] =
                if (existing.isEmpty()) spoken else "$existing $spoken"
            persistDrafts(changedId = voiceSessionId)
        }
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            // No toast: the "permission needed" string after a
            // grant only confused (L1).
            startCall(callRequestSessionId)
        } else {
            toast(getString(R.string.mic_permission_denied))
            // Permanently denied: offer the app-settings route
            // instead of re-toasting forever.
            if (!ActivityCompat.shouldShowRequestPermissionRationale(
                    this, Manifest.permission.RECORD_AUDIO,
                )
            ) {
                trackDialog(
                    AlertDialog.Builder(this)
                        .setTitle("Microphone permission")
                        .setMessage(
                            "Microphone permission is needed for calls. " +
                                "Turn it on in your phone's Settings."
                        )
                        .setNegativeButton(R.string.cancel, null)
                        .setPositiveButton("Settings") { _, _ ->
                            runCatching {
                                startActivity(
                                    Intent(
                                        Settings
                                            .ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.fromParts(
                                            "package", packageName, null,
                                        ),
                                    )
                                )
                            }
                        }
                        .show()
                )
            }
        }
    }

    private fun startVoiceInput() {
        // The external recognizer would fight the live call for
        // the mic (and can kill capture); speak in the call instead.
        if (LiveCallService.state.value.inCall) {
            toast("Live call is on — speak in the call")
            return
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "bn-BD")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak in Bengali…")
        }
        voiceSessionId = currentSessionId
        runCatching { voiceLauncher.launch(intent) }
            .onFailure {
                toast("Speech-to-text isn't available on this phone.")
            }
    }

    // ------------------------------------------------------------------ লাইভ কল প্যানেল

    private fun setupLiveCallPanel() {
        // The big panel is hidden by design (phone icon + CallPanel
        // are the call UI); its buttons are unreachable, so nothing
        // wires them. The status/timer/transcript views are still
        // painted by paintCallPanel/onCallState for state parity.
        paintCallPanel()
    }

    private fun startCall(requestedSessionId: String = currentSessionId) {
        if (callActive || LiveCallService.state.value.inCall) {
            callPanel?.show()
            return
        }
        val sessionId = requestedSessionId.ifBlank { currentSessionId }
        if (sessionId in deletedSessionIds) {
            toast("This chat was deleted — the call couldn't start.")
            return
        }
        // The chat must still exist and be ours: a session pruned
        // by an owner merge (or deleted elsewhere) must not bind
        // spoken turns into a chat the UI no longer lists.
        val known = sessions.any { it.id == sessionId } ||
            cachedStoredSessions.any { it.id == sessionId }
        val owner = ownerHashBySession[sessionId]
            ?: sessionOwnerCache[sessionId]
        val mine = runCatching {
            ChatSync(applicationContext).currentOwnerHash()
        }.getOrNull()
        // Unknown owner (never resolved, not a store/ui-only row)
        // is not "unowned": refuse until a refresh resolves it.
        // Same resolution rule as selectSession: a chat that can be
        // OPENED must be callable. The old check missed blank-but-
        // resolved owners (containsKey), so an open chat could refuse
        // the call with "no longer available".
        val ownerResolved = sessionId in ownerHashBySession ||
            sessionOwnerCache.containsKey(sessionId) ||
            sessionId in uiOnlySessionIds ||
            cachedStoredSessions.any { it.id == sessionId }
        if (!known || !ownerResolved ||
            (!owner.isNullOrBlank() && owner != OWNER_UNOWNED &&
                owner != mine)
        ) {
            toast("This chat is no longer available — the call couldn't start.")
            refreshStoredSessionsAsync()
            return
        }
        // A new call is a new turn: denial from an earlier stopped
        // typed turn must not poison its confirmations.
        confirmationDeniedSessionIds.remove(sessionId)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            callRequestSessionId = sessionId
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        // LiveCallService session_id extra পড়ে না — ব্রিজকে সরাসরি জানাই
        // কোন চ্যাটে বলা কথা/উত্তর যাবে।
        App.activeCallSessionId = sessionId
        tombstonedCallSessionId = null
        val started = startNamedService(
            LIVE_CALL_SERVICE_CLASS,
            Intent(ACTION_CALL_START).putExtra(EXTRA_SESSION_ID, sessionId),
        )
        if (!started) {
            if (App.activeCallSessionId == sessionId) {
                App.activeCallSessionId = null
            }
            setCallStatus("Couldn't start the call service")
            toast("Couldn't start the call service")
            return
        }
        callActive = true
        callMuted = false
        callStartedAtMs = System.currentTimeMillis()
        paintCallPanel()
        setCallStatus(getString(R.string.call_connecting))
        // In-context notification ask at first live call — deferred
        // until the service CONFIRMS inCall (collector in
        // observeServiceStates), not merely fired after
        // startForegroundService: that call is async, so launching the
        // permission prompt in the same breath backgrounds this
        // activity before promotion runs and the while-in-use mic FGS
        // is refused — the first-ever call died before it started,
        // and the optimistic callActive latch then blocked every
        // retry. Once promoted, the prompt backgrounding the activity
        // is harmless: the call continues in the FGS.
        pendingCallNotificationAsk = true
        callStartWatchdogSessionId = sessionId
        timerHandler.removeCallbacks(callStartWatchdog)
        timerHandler.postDelayed(
            callStartWatchdog,
            VoiceCommands.CALL_START_CONFIRM_TIMEOUT_MS,
        )
        timerHandler.removeCallbacks(timerTick)
        timerHandler.post(timerTick)
    }

    private fun stopCall() {
        timerHandler.removeCallbacks(callStartWatchdog)
        pendingCallNotificationAsk = false
        val boundSessionId = App.activeCallSessionId
            ?: tombstonedCallSessionId
            ?: currentSessionId
        // Cancel a live engine turn directly too (service state
        // can lag the actual turn).
        App.cancelActiveEngine(boundSessionId, EngineKind.LIVE)
        val sent = startNamedService(
            LIVE_CALL_SERVICE_CLASS,
            Intent(ACTION_CALL_STOP)
                .putExtra(EXTRA_SESSION_ID, boundSessionId),
        )
        if (!sent) {
            // startNamedService's fallback stopService kills the
            // service, whose onDestroy clears its state flow; the
            // collector then flips the UI. Say so honestly meanwhile.
            toast("There was a problem stopping the call.")
            if (!LiveCallService.state.value.inCall) {
                callActive = false
                timerHandler.removeCallbacks(timerTick)
                paintCallPanel()
                setCallStatus("Call ended")
            }
            return
        }
        // UI flips on service-state confirmation (collector), not
        // optimistically: a failed end must not paint "ended".
        setCallStatus("Ending the call…")
    }

    private val btnCallMuteView by lazy {
        findViewById<Button>(R.id.btnCallMute)
    }
    private val btnCallToggleView by lazy {
        findViewById<Button>(R.id.btnCallToggle)
    }
    private val btnCallPttView by lazy {
        findViewById<View>(R.id.btnCallPtt)
    }
    private val tvCallTranscriptView by lazy {
        findViewById<TextView>(R.id.tvCallTranscript)
    }
    private val tvCallStatusView by lazy {
        findViewById<TextView>(R.id.tvCallStatus)
    }

    private fun paintCallPanel() {
        btnCallMuteView.text =
            getString(if (callMuted) R.string.call_unmute else R.string.call_mute)
        btnCallToggleView.text =
            getString(if (callActive) R.string.call_end else R.string.call_start)
        btnCallMuteView.visibility =
            if (callActive) View.VISIBLE else View.GONE
        btnCallPttView.visibility =
            if (callActive) View.VISIBLE else View.GONE
        tvCallTimer?.visibility =
            if (callActive) View.VISIBLE else View.GONE
        if (!callActive) {
            tvCallTranscriptView.visibility = View.GONE
        }
    }

    private fun setCallStatus(text: String) {
        tvCallStatusView.text = text
    }

    private fun onCallState(intent: Intent) {
        when (intent.getStringExtra(EXTRA_STATE)) {
            "connecting" -> setCallStatus(getString(R.string.call_connecting))
            "thinking" -> setCallStatus(getString(R.string.agent_thinking))
            "waking" -> setCallStatus(getString(R.string.call_waking))
            "listening" -> setCallStatus(getString(R.string.call_listening))
            "speaking" -> setCallStatus(getString(R.string.call_speaking))
            "failed" -> {
                callActive = false
                clearTombstonedCallBinding()
                timerHandler.removeCallbacks(timerTick)
                paintCallPanel()
                setCallStatus(getString(R.string.call_failed))
                // প্যানেল লুকানো — ব্যর্থতা toast-এ না জানালে দেখাই যাবে না।
                toast(getString(R.string.call_failed))
            }
            "ended" -> {
                callActive = false
                clearTombstonedCallBinding()
                timerHandler.removeCallbacks(timerTick)
                paintCallPanel()
                setCallStatus("Call ended")
            }
        }
        // Transcript paints only in the call's own chat: switching
        // chats must not let chat A's call lines repaint over B.
        intent.getStringExtra(EXTRA_TRANSCRIPT)
            ?.takeIf {
                it.isNotBlank() && callActive &&
                    App.activeCallSessionId == currentSessionId
            }?.let { line ->
                tvCallTranscriptView.text = line
                tvCallTranscriptView.visibility = View.VISIBLE
            }
    }

    private fun clearTombstonedCallBinding() {
        val tombstoned = tombstonedCallSessionId ?: return
        if (App.activeCallSessionId == tombstoned) {
            App.activeCallSessionId = null
        }
        tombstonedCallSessionId = null
    }

    // ------------------------------------------------------------------ সার্ভিস / ব্রডকাস্ট

    private fun registerEventReceiver() {
        val filter = IntentFilter().apply {
            addAction(ACTION_AGENT_EVENT)
            addAction(ACTION_SESSIONS_CHANGED)
            addAction(ACTION_CALL_STATE)
            addAction(ACTION_PREVIEW_REFRESH)
        }
        // Android 13+: কাস্টম অ্যাকশনে RECEIVER_NOT_EXPORTED বাধ্যতামূলক।
        ContextCompat.registerReceiver(
            this, eventReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    private fun startAgentService(intent: Intent): Boolean =
        startNamedService(AGENT_WORK_SERVICE_CLASS, intent)

    private fun startNamedService(className: String, intent: Intent): Boolean {
        val serviceIntent = Intent(intent).setClassName(packageName, className)
        // শুধু START-এ startForegroundService: STOP/END/TOGGLE_MUTE-এও FGS
        // start দিলে সার্ভিসকে আবার startForeground ডাকতে হয়, নইলে
        // "did not then call Service.startForeground()" crash হতে পারে
        // (mute toggle সেই পথে promote-ই করে না)। চলমান সার্ভিসে plain
        // startService-ই সঠিক; সার্ভিস না চললেও UI foreground বলে চলবে,
        // আর ওই branch-গুলো নিজেরাই promote করে থামে।
        val foregroundStart = intent.action == ACTION_AGENT_START ||
            intent.action == ACTION_CALL_START
        return try {
            if (foregroundStart) {
                ContextCompat.startForegroundService(this, serviceIntent)
            } else {
                startService(serviceIntent)
            }
            true
        } catch (_: Exception) {
            if (!foregroundStart) {
                // থামানোর অনুরোধ পৌঁছায়নি — সার্ভিসটাই বন্ধ করে দিই।
                runCatching {
                    stopService(Intent().setClassName(packageName, className))
                }
            }
            false
        }
    }

    /**
     * সার্ভিসের StateFlow-ই সত্য: notification থেকে stop/mute/end হলে
     * প্যানেল/বোতামও মিলে যায় (broadcast মিস হলেও)। Optimistic UI
     * অবস্থা এখানে উল্টায় না — flow শুধু বদলালেই emit করে।
     */
    private fun observeServiceStates() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                AgentWorkService.state.collect { state ->
                    val previousRunning = runningChatId
                    runningChatId =
                        if (state.running) state.chatId else null
                    if (state.running && state.chatId != null &&
                        state.jobId != null &&
                        state.jobId != lastSeenRunningJobId
                    ) {
                        // A DIFFERENT job started: denial recorded
                        // for an earlier stopped turn does not carry
                        // in — even if this collector was stopped
                        // across the stop->restart (M10). Same job
                        // re-emissions never clear a stop denial.
                        lastSeenRunningJobId = state.jobId
                        clearThinkingFinished(state.chatId)
                        confirmationDeniedSessionIds.remove(state.chatId)
                    }
                    if (!state.running) {
                        // The chat that was running is done (also
                        // when the service was killed and reports a
                        // bare idle). Queued / just-sent chats stay:
                        // an idle emission right after send must not
                        // reopen the double-send window. The stuck
                        // watchdog clears jobs that never start.
                        listOfNotNull(state.chatId, previousRunning)
                            .distinct()
                            .forEach {
                                localWorkingChatIds.remove(it)
                                localWorkingSinceMs.remove(it)
                                retainedTurnBySession.remove(it)
                                // Always an explicit idle status:
                                // free-text working status must not
                                // stick forever. Error/cancel labels
                                // are terminal already; keep them.
                                val current = statusBySession[it]
                                if (current != "Something went wrong" &&
                                    current != "Queued job cancelled"
                                ) {
                                    statusBySession[it] =
                                        getString(R.string.agent_done)
                                }
                                if (it in deletedSessionIds) {
                                    appScope.launch {
                                        deleteChatEverywhere(it)
                                    }
                                }
                            }
                    }
                    refreshWorkingUi(
                        // Service status belongs to the running
                        // chat only; never paint it in another
                        // chat's header on an idle emission.
                        serviceStatus = state.statusText
                            .takeIf {
                                it.isNotBlank() && state.running &&
                                    state.chatId == currentSessionId
                            },
                    )
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                LiveCallService.state.collect { state ->
                    if (state.inCall) {
                        // Start confirmed: disarm the watchdog and run
                        // the deferred notification ask (safe now that
                        // the mic FGS is promoted).
                        timerHandler.removeCallbacks(callStartWatchdog)
                        callStartWatchdogSessionId = null
                        if (pendingCallNotificationAsk) {
                            pendingCallNotificationAsk = false
                            NotificationPermission.maybeRequestOnce(
                                this@MainActivity,
                                notificationPermissionLauncher,
                            )
                        }
                    }
                    if (state.inCall && !callActive) {
                        callActive = true
                        callStartedAtMs = state.startedAtWallMs
                            .takeIf { it > 0 }
                            ?: System.currentTimeMillis()
                        paintCallPanel()
                        timerHandler.removeCallbacks(timerTick)
                        timerHandler.post(timerTick)
                    } else if (!state.inCall && callActive) {
                        // Includes a refused start: the service now
                        // emits a distinct terminal state, so this
                        // clears the optimistic latch and the next
                        // phone tap retries instead of only reopening
                        // the panel.
                        callActive = false
                        pendingCallNotificationAsk = false
                        timerHandler.removeCallbacks(callStartWatchdog)
                        callStartWatchdogSessionId = null
                        clearTombstonedCallBinding()
                        timerHandler.removeCallbacks(timerTick)
                        paintCallPanel()
                        setCallStatus("Call ended")
                    }
                    if (state.inCall && state.muted != callMuted) {
                        callMuted = state.muted
                        btnCallMuteView.text = getString(
                            if (callMuted) R.string.call_unmute
                            else R.string.call_mute,
                        )
                    }
                }
            }
        }
    }

    /**
     * True for a connector OAuth redirect this activity must forward to
     * [ConnectorOAuth.handleCallback]:
     *  - non-Google: `websitebuilder://oauth/<connectorId>?code&state`
     *  - Google: `com.googleusercontent.apps.<client-id-prefix>:`
     *    `/oauth2redirect/<connectorId>?code&state` (reversed-client-ID
     *    scheme, single slash, no host — see Connectors.googleRedirectUri
     *    and the manifest placeholder intent-filter). Android only
     *    delivers the exact scheme declared in the manifest; the shape
     *    checks here are defence in depth, and handleCallback still
     *    verifies the state nonce + pending handshake before trusting
     *    any code, so a crafted URI cannot connect anything by itself.
     */
    private fun isConnectorOAuthRedirect(data: Uri): Boolean {
        if (data.scheme == "websitebuilder" && data.host == "oauth") return true
        val scheme = data.scheme?.lowercase(Locale.ROOT) ?: return false
        val prefix = scheme.removePrefix("com.googleusercontent.apps.")
        if (prefix == scheme || prefix.isEmpty() ||
            !prefix.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
        ) {
            return false
        }
        val segments = data.pathSegments
        return segments.size == 2 &&
            segments[0] == "oauth2redirect" &&
            segments[1].isNotBlank()
    }

    private fun handleLaunchIntent(intent: Intent?, freshLaunch: Boolean) {
        intent ?: return
        // Connector OAuth redirect: websitebuilder://oauth/<id>?code&state,
        // or Google's com.googleusercontent.apps.<prefix>:/oauth2redirect/<id>
        // (manifest intent-filters)। Fragment তৈরি থাকুক বা না থাকুক,
        // সরাসরি ConnectorOAuth-এ দিই — cold start-এও কাজ করে।
        val data = intent.data
        if (freshLaunch && data != null && isConnectorOAuthRedirect(data)) {
            navigateToPage(TAB_CONNECTORS)
            intent.data = null
            // Process scope: activity death mid-exchange must not
            // cancel after the auth code was consumed.
            val appContext = applicationContext
            appScope.launch {
                val result = ConnectorOAuth.handleCallback(
                    appContext,
                    ConnectorStore(appContext),
                    ConnectorConfig(appContext),
                    data,
                )
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    // Pass-4 L1: shared mapping — a connected-but-
                    // unverified result is not "সংযোগ ব্যর্থ:".
                    toast(connectorOAuthResultToastBn(result))
                }
            }
            return
        }
        // Notification extras only on a fresh launch / onNewIntent:
        // recreation must not jump back to the notification's
        // chat/tab. Extras are cleared after handling either way.
        if (!freshLaunch) return
        val targetChatId = intent.getStringExtra(EXTRA_SESSION_ID)
            ?: intent.getStringExtra("bg_chat_id")
        val openTab = intent.getStringExtra(EXTRA_OPEN_TAB)
        val openCall = intent.getBooleanExtra(EXTRA_OPEN_CALL, false) ||
            intent.getBooleanExtra("bg_open_live_call", false)
        intent.removeExtra(EXTRA_SESSION_ID)
        intent.removeExtra("bg_chat_id")
        intent.removeExtra(EXTRA_OPEN_TAB)
        intent.removeExtra(EXTRA_OPEN_CALL)
        intent.removeExtra("bg_open_live_call")
        targetChatId?.takeIf { it.isNotBlank() }?.let { id ->
            val knownOwner = ownerHashBySession[id]
                ?: sessionOwnerCache[id].orEmpty()
            val mine = runCatching {
                ChatSync(applicationContext).currentOwnerHash()
            }.getOrNull()
            if (knownOwner.isNotBlank() &&
                knownOwner != OWNER_UNOWNED && knownOwner != mine
            ) {
                // Stale notification for another account's chat:
                // never open it under this account.
                refreshStoredSessionsAsync()
            } else if (sessions.any { it.id == id } &&
                (knownOwner.isNotBlank() || id in uiOnlySessionIds ||
                    cachedStoredSessions.any { it.id == id })
            ) {
                selectSession(id, closeDrawer = false)
            } else {
                // Chat created in background after onCreate: look it
                // up in the store and materialise it, never silently
                // land on the wrong chat.
                val appContext = applicationContext
                val navAtTap = navigationGeneration
                lifecycleScope.launch {
                    val resolved = withContext(Dispatchers.IO) {
                        runCatching {
                            val sync = ChatSync(appContext)
                            val owner = sync.ownerHashOf(id)
                            if (owner.isNotBlank() &&
                                owner != sync.currentOwnerHash()
                            ) {
                                null
                            } else {
                                SessionStore(appContext)
                                    .getSession(id)?.let { it to owner }
                            }
                        }.getOrNull()
                    }
                    // Only auto-select if the user has not navigated
                    // to another chat while this resolved.
                    if (resolved != null && !isDestroyed &&
                        id !in deletedSessionIds &&
                        navigationGeneration == navAtTap
                    ) {
                        // Parity UI H4: record the verified owner
                        // BEFORE ensure/select, or selectSession's
                        // owner gate refuses this background-created
                        // chat on the first tap. Blank = resolved
                        // unowned, persisted as the explicit marker.
                        sessionOwnerCache[id] =
                            resolved.second.ifBlank { OWNER_UNOWNED }
                        ensureUiSession(resolved.first)
                        selectSession(id, closeDrawer = false)
                    }
                }
            }
        }
        when (openTab) {
            "preview" -> navigateToPage(TAB_PREVIEW)
            "files" -> navigateToPage(TAB_FILES)
            "browser" -> navigateToPage(TAB_BROWSER)
            "keys" -> navigateToPage(TAB_KEYS)
            "connectors" -> navigateToPage(TAB_CONNECTORS)
            "chat" -> navigateToPage(TAB_CHAT)
        }
        if (openCall) {
            // Notification tap during a live call: bring the full call
            // screen forward. callActive may lag on cold start (the
            // state collector is async), so ask the service directly.
            // No call running: never auto-start one from a notification.
            if (callActive || LiveCallService.state.value.inCall) {
                callPanel?.show()
            } else {
                setCallStatus(getString(R.string.call_start))
            }
        }
    }

    // ------------------------------------------------------------------ UI ক্যাশ (prefs)

    private fun loadSessions() {
        val mine = runCatching {
            ChatSync(applicationContext).currentOwnerHash()
        }.getOrNull()
        // Chats whose owner is unknown (legacy prefs rows written
        // before the owner field): listed, but not auto-opened
        // when a known-eligible chat exists — cold start signed
        // out / as another account must not open the previous
        // account's chat before the first refresh prunes it.
        val unknownOwnerIds = mutableSetOf<String>()
        try {
            val array = JSONArray(prefs.getString(KEY_SESSIONS, "[]"))
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val id = obj.getString("id")
                if (id in deletedSessionIds) continue
                val owner = obj.optString("owner")
                when {
                    owner == OWNER_UNOWNED -> {
                        sessionOwnerCache[id] = owner
                    }
                    owner.isNotBlank() -> {
                        sessionOwnerCache[id] = owner
                        if (owner != mine) continue
                    }
                    else -> {
                        // Unknown owner (legacy row, or a blank
                        // owner persisted before ownership was
                        // resolved): do not list or auto-open it.
                        // The owner-filtered store refresh re-adds
                        // it if it is really ours/unowned (H3).
                        unknownOwnerIds.add(id)
                        continue
                    }
                }
                sessions.add(
                    UiSession(
                        id = id,
                        title = normalizeSessionTitle(
                            obj.optString("title"),
                        ),
                        updatedAt = obj.optLong("updated_at", 0L),
                    )
                )
            }
        } catch (_: Exception) {
            sessions.clear()
        }
        // SessionStore chats merge in off the main thread
        // (refreshStoredSessionsAsync in onCreate): disk IO here
        // would block first frame on a slow phone.
        sessions.sortByDescending { it.updatedAt }
        if (sessions.isEmpty()) {
            val fresh = UiSession(
                id = UUID.randomUUID().toString(),
                title = DEFAULT_SESSION_TITLE,
                updatedAt = System.currentTimeMillis(),
            )
            sessions.add(fresh)
            uiOnlySessionIds.add(fresh.id)
            persistSessionSets()
            // Publish the provider snapshot without overwriting
            // prefs: unknown-owner rows dropped above must survive
            // in prefs until the owner-filtered refresh resolves
            // them (a failed refresh must not erase them).
            uiSessionSnapshot = sessions.map {
                Session(id = it.id, title = it.title, updatedAtMs = it.updatedAt)
            }
        }
        val preferred = prefs.getString(KEY_CURRENT_SESSION, null)
            ?.takeIf { id -> sessions.any { it.id == id } }
        currentSessionId = preferred
            ?: sessions.first().id
    }

    private fun snapshotSessions(): Pair<List<SessionRow>, Long> {
        // Publish the provider snapshot first (main thread copy).
        uiSessionSnapshot = sessions.map {
            Session(id = it.id, title = it.title, updatedAtMs = it.updatedAt)
        }
        return synchronized(persistLock) {
            sessions.map {
                val resolved = ownerHashBySession[it.id]
                val owner = when {
                    !resolved.isNullOrBlank() -> resolved
                    // Refresh resolved this row as unowned, or it
                    // is a ui-only chat created here: persist the
                    // explicit unowned marker, never a bare blank
                    // that reads as "unknown" next launch.
                    resolved != null || it.id in uiOnlySessionIds ->
                        OWNER_UNOWNED
                    else -> sessionOwnerCache[it.id].orEmpty()
                }
                if (owner.isNotBlank()) {
                    sessionOwnerCache[it.id] = owner
                }
                SessionRow(it.id, it.title, it.updatedAt, owner)
            } to sessionsSeq.incrementAndGet()
        }
    }

    private fun sessionsJson(snapshot: List<SessionRow>): String {
        val array = JSONArray()
        snapshot.forEach { row ->
            array.put(
                JSONObject()
                    .put("id", row.id)
                    .put("title", row.title)
                    .put("updated_at", row.updatedAt)
                    .apply {
                        // Unresolved ownership: omit the field
                        // entirely so next launch treats the
                        // row as unknown, not as unowned (H3).
                        if (row.owner.isNotBlank()) {
                            put("owner", row.owner)
                        }
                    }
            )
        }
        return array.toString()
    }

    private fun saveSessions(commit: Boolean = false) {
        val (snapshot, mySeq) = snapshotSessions()
        enqueuePersist(sessionsSeq, mySeq, commit) {
            val editor = prefs.edit()
                .putString(KEY_SESSIONS, sessionsJson(snapshot))
            // Delete path commits: apply() can lose the removal if
            // the process is killed before the async flush.
            if (commit) editor.commit() else editor.apply()
        }
    }

    private data class SessionRow(
        val id: String,
        val title: String,
        val updatedAt: Long,
        val owner: String,
    )

    private fun messagesKey(sessionId: String) = "messages_$sessionId"

    /** Prefs-cache messages only (no SessionStore merge). Returns
     *  a copy: the cached list itself is never handed out, so IO
     *  readers and main-thread appends cannot tear each other. */
    private fun loadCachedMessages(
        sessionId: String,
    ): MutableList<ChatItem.Message> {
        if (sessionId in deletedSessionIds) return mutableListOf()
        messageCache[sessionId]?.let {
            return synchronized(it) { it.toMutableList() }
        }
        val result = mutableListOf<ChatItem.Message>()
        try {
            val array = JSONArray(prefs.getString(messagesKey(sessionId), "[]"))
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val options = mutableListOf<String>()
                obj.optJSONArray("options")?.let { optArray ->
                    for (j in 0 until optArray.length()) options.add(optArray.optString(j))
                }
                result.add(
                    ChatItem.Message(
                        id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                        role = runCatching {
                            ChatItem.Role.valueOf(obj.optString("role"))
                        }.getOrDefault(ChatItem.Role.ASSISTANT),
                        text = obj.optString("text"),
                        options = options,
                        timestampMs = obj.optLong("ts", System.currentTimeMillis()),
                        trainsOnPrompts = obj.optBoolean("trains", false),
                        checkpointId = obj.optString("checkpointId")
                            .takeIf { it.isNotBlank() },
                    )
                )
            }
        } catch (_: Exception) {
            // নষ্ট ক্যাশ হলে খালি চ্যাট — ক্র্যাশ নয়।
        }
        val cached = Collections.synchronizedList(result)
        val raced = messageCache.putIfAbsent(sessionId, cached)
        return synchronized(raced ?: cached) {
            (raced ?: cached).toMutableList()
        }
    }

    /**
     * Merge, never size-heuristic: SessionStore is the base (capped
     * at the newest 200), prefs-cache copies enrich matching store
     * messages with the options / training-lane chip the store does
     * not carry, and cache-only messages (UI error bubbles, chip-only
     * replies) are kept in timestamp order. Runs on IO.
     */
    /** Cached display text vs stored prompt text for one attachment
     *  send: both start with the typed base (display adds a short
     *  note, prompt adds the path note). */
    private fun attachmentBaseMatches(
        displayText: String,
        promptText: String,
    ): Boolean {
        // Both notes start with the same marker after a blank line
        // (display: "\n\n📎 <name>…", prompt: "\n\n📎 সংযুক্ত
        // ফাইল…"). Match on the FULL typed base before the marker,
        // never the first line: two sends sharing a first line
        // ("ঠিক আছে", greetings) cross-matched and consumed each
        // other's cache bubble.
        val marker = "\n\n📎"
        if (!displayText.contains(marker) ||
            !promptText.contains(marker)
        ) {
            return false
        }
        val base = displayText.substringBefore(marker).trim()
        val promptBase = promptText.substringBefore(marker).trim()
        return base.isNotEmpty() && base == promptBase
    }

    private fun loadMessages(
        context: Context,
        sessionId: String,
    ): List<ChatItem> {
        // Prefs cache serves only when the chat is not deleted /
        // foreign-owned (ChatSync gate): another account's cached
        // bubbles must never render after a switch.
        // Same gate for cache AND stored history: gating only the
        // cache rendered the other account's full transcript.
        val sync = ChatSync(context)
        val canServe = runCatching {
            sync.canOpenChat(sessionId)
        }.getOrDefault(false)
        if (!canServe) return emptyList()
        val cached = loadCachedMessages(sessionId).toList()
        // Durable Action history: rebuild tool steps from the
        // persisted transcript (blank-content assistant records
        // still carry their toolCalls), so kill/relaunch and
        // background/other-chat turns keep their cards. The
        // caller merges these by id over the live stash and
        // sweeps still-RUNNING steps when no turn is live.
        val storedRaw = runCatching {
            sync.storedMessagesForCurrentAccount(
                sessionId, MAX_CACHED_MESSAGES,
            )
        }.getOrDefault(emptyList())
        val restoredSteps =
            ActionHistoryRestore.stepsFromMessages(storedRaw)
        val stored = runCatching {
            storedRaw
                .filter { it.content.isNotBlank() }
                .map { message ->
                    ChatItem.Message(
                        id = message.id,
                        role = when (message.role) {
                            MessageRole.USER -> ChatItem.Role.USER
                            MessageRole.ERROR -> ChatItem.Role.ERROR
                            MessageRole.SYSTEM, MessageRole.TOOL ->
                                ChatItem.Role.SYSTEM
                            MessageRole.ASSISTANT -> ChatItem.Role.ASSISTANT
                        },
                        text = message.content,
                        timestampMs = message.createdAtMs,
                        checkpointId = message.checkpointId?.takeIf { it.isNotBlank() },
                    )
                }
        }.getOrDefault(emptyList())
        if (sessionId in deletedSessionIds) return emptyList()
        if (stored.isEmpty()) return cached + restoredSteps
        val unmatched = cached.toMutableList()
        val merged = stored.map { message ->
            // Match tiers: shared id, then exact role+text (closest
            // timestamp, so repeated identical replies keep their
            // own options), then attachment sends — the store holds
            // promptText with the project-path note while the cache
            // holds displayText; they share the typed base text and
            // a near timestamp.
            val candidates = unmatched.withIndex().filter { (_, it) ->
                it.role == message.role && (
                    it.id == message.id ||
                        it.text == message.text ||
                        (message.role == ChatItem.Role.USER &&
                            kotlin.math.abs(
                                it.timestampMs - message.timestampMs,
                            ) <= 10 * 60 * 1000L &&
                            attachmentBaseMatches(it.text, message.text))
                    )
            }
            val matchIndex = candidates.minByOrNull { (_, it) ->
                when {
                    it.id == message.id -> -2L
                    it.text == message.text ->
                        kotlin.math.abs(
                            it.timestampMs - message.timestampMs,
                        )
                    else -> Long.MAX_VALUE / 2 +
                        kotlin.math.abs(
                            it.timestampMs - message.timestampMs,
                        )
                }
            }?.index ?: -1
            if (matchIndex < 0) {
                message
            } else {
                val match = unmatched.removeAt(matchIndex)
                message.copy(
                    // User bubble shows the display text, never the
                    // raw attachment-path prompt note.
                    text = if (message.role == ChatItem.Role.USER) {
                        match.text
                    } else {
                        message.text
                    },
                    options = match.options,
                    trainsOnPrompts = match.trainsOnPrompts,
                    checkpointId = message.checkpointId?.takeIf { it.isNotBlank() }
                        ?: match.checkpointId?.takeIf { it.isNotBlank() },
                )
            }
        }
        // Cache-only leftovers (blank chip bubbles included) join in
        // timestamp order; duplicates already matched above are gone.
        // Restored steps ride along; submit interleaves them into
        // their turns by timestamp.
        return (merged + unmatched)
            .sortedBy { it.timestampMs }
            .takeLast(MAX_CACHED_MESSAGES) + restoredSteps
    }

    private fun persistMessage(item: ChatItem.Message) {
        val sessionId = currentSessionId
        if (sessionId.isBlank() || sessionId in deletedSessionIds) return
        val generation = cacheGenerations[sessionId] ?: 0
        // Whole load+append+serialise on the ordered persist
        // thread: first append after cold start used to parse up
        // to 200 cached messages on the main thread, and the single
        // shared debounce job cancelled another chat's pending
        // write when appends crossed chats within 300ms. Ordered
        // per-session tasks cannot lose each other's bubbles.
        val job = persistScope.launch {
            if (sessionId in deletedSessionIds ||
                (cacheGenerations[sessionId] ?: 0) != generation ||
                !runCatching {
                    ChatSync(applicationContext)
                        .canServeCachedMessages(sessionId)
                }.getOrDefault(false)
            ) {
                return@launch
            }
            loadCachedMessages(sessionId)
            val cached = messageCache[sessionId] ?: return@launch
            val snapshot = synchronized(cached) {
                val existingIndex = cached.indexOfFirst { it.id == item.id }
                if (existingIndex >= 0) {
                    cached[existingIndex] = item
                } else {
                    cached.add(item)
                }
                while (cached.size > MAX_CACHED_MESSAGES) {
                    cached.removeAt(0)
                }
                cached.toList()
            }
            if (sessionId in deletedSessionIds ||
                (cacheGenerations[sessionId] ?: 0) != generation
            ) {
                return@launch
            }
            val array = JSONArray()
            snapshot.forEach { message ->
                array.put(
                    JSONObject()
                        .put("id", message.id)
                        .put("role", message.role.name)
                        .put("text", message.text)
                        .put("options", JSONArray(message.options))
                        .put("ts", message.timestampMs)
                        .put("trains", message.trainsOnPrompts)
                        .apply {
                            message.checkpointId?.takeIf { it.isNotBlank() }?.let {
                                put("checkpointId", it)
                            }
                        }
                )
            }
            if (sessionId !in deletedSessionIds &&
                (cacheGenerations[sessionId] ?: 0) == generation
            ) {
                prefs.edit()
                    .putString(messagesKey(sessionId), array.toString())
                    .apply()
            }
        }
        // Per-session job registry: delete cancels this chat's
        // queued cache writes (generation guard is the backstop).
        val jobs = cachePersistJobs.getOrPut(sessionId) {
            Collections.newSetFromMap(ConcurrentHashMap())
        }
        jobs.add(job)
        job.invokeOnCompletion { jobs.remove(job) }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        // ট্যাব ক্রম
        private const val TAB_CHAT = 0
        private const val TAB_PREVIEW = 1
        private const val TAB_FILES = 2
        private const val TAB_BROWSER = 3
        private const val TAB_KEYS = 4
        private const val TAB_CONNECTORS = 5

        // মোড
        const val MODE_CODER = "coder"
        const val MODE_GENERAL = "general"
        const val MODE_IMAGE = "image"
        const val MODE_SEARCH = "search"

        // সার্ভিস ক্লাস (নাম দিয়ে — সরাসরি নির্ভরতা নেই)
        private const val AGENT_WORK_SERVICE_CLASS =
            "com.farid.websitebuilder.bg.AgentWorkService"
        private const val LIVE_CALL_SERVICE_CLASS =
            "com.farid.websitebuilder.bg.LiveCallService"

        // UI → chat broadcast (বার্তা SessionStore-এ তোলার জন্য)
        const val ACTION_SEND_MESSAGE = "com.farid.websitebuilder.action.SEND_MESSAGE"
        const val ACTION_CALL_CONTROL = "com.farid.websitebuilder.action.CALL_CONTROL"

        // bg স্লাইসের আসল service action (string হিসেবে — সরাসরি নির্ভরতা নেই)
        const val ACTION_AGENT_START = "com.farid.websitebuilder.bg.AGENT_START"
        const val ACTION_AGENT_STOP = "com.farid.websitebuilder.bg.AGENT_STOP"
        const val ACTION_CALL_START = "com.farid.websitebuilder.bg.CALL_START"
        const val ACTION_CALL_STOP = "com.farid.websitebuilder.bg.CALL_END"

        // সার্ভিস/chat → UI ব্রডকাস্ট
        const val ACTION_AGENT_EVENT = "com.farid.websitebuilder.action.AGENT_EVENT"
        const val ACTION_SESSIONS_CHANGED = "com.farid.websitebuilder.action.SESSIONS_CHANGED"
        const val ACTION_CALL_STATE = "com.farid.websitebuilder.action.CALL_STATE"
        const val ACTION_PREVIEW_REFRESH = "com.farid.websitebuilder.action.PREVIEW_REFRESH"

        // Extras
        const val EXTRA_SESSION_ID = "session_id"
        const val EXTRA_JOB_ID = "job_id"
        const val EXTRA_CHAT_ID = "chat_id"
        const val EXTRA_LABEL = "label"
        const val EXTRA_TEXT = "text"
        const val EXTRA_MODE = "mode"
        const val EXTRA_TYPE = "type"
        const val EXTRA_TITLE = "title"
        const val EXTRA_DETAIL = "detail"
        const val EXTRA_TOOL_NAME = "tool_name"
        const val EXTRA_ARGUMENTS = "arguments"
        const val EXTRA_RESULT = "result"
        const val EXTRA_ERROR = "error"
        const val EXTRA_DIFF = "diff"
        const val EXTRA_CHECKPOINT_ID = "checkpoint_id"
        const val EXTRA_STATUS = "status"
        const val EXTRA_STEP_ID = "step_id"
        const val EXTRA_OPTIONS = "options"
        // Boolean: turn ran on a free lane that may train on prompts —
        // the bubble shows the honest label chip.
        const val EXTRA_TRAINS_ON_PROMPTS = "trains_on_prompts"
        const val EXTRA_SESSIONS_JSON = "sessions_json"
        const val EXTRA_CONTROL = "control"
        const val EXTRA_STATE = "state"
        const val EXTRA_TRANSCRIPT = "transcript"
        const val EXTRA_OPEN_TAB = "open_tab"
        const val EXTRA_OPEN_CALL = "open_call"

        private const val PREFS = "ui_main"
        private const val THEME_PREFS = "ui_theme"
        private const val KEY_THEME_MODE = "night_mode"
        private const val KEY_SESSIONS = "sessions"
        private const val KEY_CURRENT_SESSION = "current_session"
        private const val KEY_LAST_TAB = "last_tab"
        /** Legacy drafts mirror key: migrated once, then removed. */
        private const val KEY_DRAFTS = "drafts_json"
        private const val KEY_MODES = "modes_json"
        private const val KEY_DELETED = "deleted_session_ids"
        private const val KEY_UI_ONLY = "ui_only_session_ids"
        private const val STATE_TAB = "state_tab"
        private const val STATE_SESSION = "state_session"
        private const val STATE_DRAWER_OPEN = "state_drawer_open"
        private const val STATE_SCROLL_POS = "state_scroll_pos"
        private const val STATE_SCROLL_OFFSET = "state_scroll_offset"
        private const val STATE_TOOL_STEPS = "state_tool_steps"
        private const val DEFAULT_SESSION_TITLE = "New chat"

        /**
         * Pre-English-UI default title, still stored on old
         * sessions: recognised as the default (first message
         * renames it) but never displayed for new chats.
         */
        private const val LEGACY_DEFAULT_SESSION_TITLE = "নতুন চ্যাট"

        /** Blank/legacy-default titles display as "New chat". */
        private fun normalizeSessionTitle(title: String): String =
            if (title.isBlank() ||
                title == LEGACY_DEFAULT_SESSION_TITLE
            ) {
                DEFAULT_SESSION_TITLE
            } else {
                title
            }
        /** Persisted owner marker: ownership resolved as unowned. */
        private const val OWNER_UNOWNED = "unowned"
        private const val MAX_CACHED_MESSAGES = 200

        /** Process scope for work activity death must not cancel:
         *  sign-in/out, connector OAuth, chat delete, restore. */
        private val appScope =
            CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** Ordered off-main prefs writes (drafts/modes/sessions). */
        private val persistScope = CoroutineScope(
            SupervisorJob() +
                Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, "ui-persist").apply { isDaemon = true }
                }.asCoroutineDispatcher(),
        )

        private const val MAX_DELETED_IDS = 200

        /** One-time startup services already ran in this process. */
        @Volatile
        private var startupServicesDone = false

        /** Process-scope: an activity recreate mid sign-in/out must
         *  not mint a fresh mutex and let the two overlap. */
        private val authMutex = Mutex()

        /** Process-scope: confirmation dialogs serialise across
         *  activity instances (chat + live call turns). */
        private val confirmationMutex = Mutex()

        /** Chats whose turn the user stopped/deleted: a confirmation
         *  dialog for one must deny even if tapped after the stop.
         *  Process-scope so recreate cannot re-enable it. Cleared
         *  when a new turn for the chat starts. */
        private val confirmationDeniedSessionIds: MutableSet<String> =
            Collections.newSetFromMap(ConcurrentHashMap())

        /** Serialises browser rehosts process-wide: a second account
         *  switch waits for the first prepare+replace, instead of
         *  prepare returning early (idempotent flag) while the
         *  first clear is still wiping storage/jar. */
        private val browserRehostMutex = Mutex()

        /** Turn sent from here and not yet finished, per chat.
         *  Queued cancel/delete must clear THIS turn from App's
         *  in-memory pending queue (by prompt+sendId) as well as
         *  the persisted copy, or the service runs it in full when
         *  it reaches it. Process-scope: a delete from a destroyed
         *  instance must still clear the live process's turn. */
        private data class RetainedTurn(
            val promptText: String,
            val sendId: String,
            val jobId: String,
            val preAuthorizedEdits: Boolean = false,
        )
        private val retainedTurnBySession =
            ConcurrentHashMap<String, RetainedTurn>()
        private val retainedTurnLock = Any()

        /** Queued turns the user cancelled: their service job may
         *  still be reached and fail honestly; swallow that error. */
        private val cancelledQueuedSessionIds: MutableSet<String> =
            Collections.newSetFromMap(ConcurrentHashMap())

        private const val FAILED_SEND_WINDOW_MS = 10 * 60 * 1000L

        // ---- Process-scope UI state (pass 5 H1/H4/M6) ----
        // Persist serialisation: lock + sequence counters are
        // process-wide, so an old instance's queued write and a new
        // instance's delete commit order against ONE counter set.
        private val persistLock = Any()
        private val draftsSeq = AtomicLong(0)
        private val modesSeq = AtomicLong(0)
        private val sessionSetsSeq = AtomicLong(0)
        private val sessionsSeq = AtomicLong(0)

        private val composerDrafts = ConcurrentHashMap<String, String>()
        private val persistedDraftIds: MutableSet<String> =
            Collections.newSetFromMap(ConcurrentHashMap())
        private val pendingDeleteDrafts =
            ConcurrentHashMap<String, String>()
        /** Definitive-outcome waiters per in-flight delete (parity
         *  UI H3): a second delete tap for the same chat joins the
         *  running delete instead of re-running it. Process-scope
         *  so a recreate mid-delete still delivers the outcome. */
        private val deleteOutcomeWaiters =
            ConcurrentHashMap<
                String, MutableList<(DeleteChatOutcome) -> Unit>,
                >()
        /** Bumped on every local draft edit/clear, so an async draft
         *  load that started earlier cannot resurrect cleared text. */
        private val draftGenerations = ConcurrentHashMap<String, Long>()
        /** Owner hash the legacy-draft migration last ran for in
         *  this process (retry when the account changes). */
        @Volatile
        private var draftMigrationOwner: String? = null

        private val approveEditsNextTurn: MutableSet<String> =
            Collections.newSetFromMap(ConcurrentHashMap())
        private val modeBySession = ConcurrentHashMap<String, String>()
        private val deletedSessionIds: MutableSet<String> =
            Collections.newSetFromMap(ConcurrentHashMap())
        private val uiOnlySessionIds: MutableSet<String> =
            Collections.newSetFromMap(ConcurrentHashMap())
        private val toolStepsBySession =
            ConcurrentHashMap<String, List<ChatItem.ToolStep>>()
        /** Thinking steps per chat (live working row + preserved
         *  previous-turn thoughts), kept across switches like
         *  tool steps so each turn's Action history card keeps
         *  its thought when the user switches away and back. */
        private val thinkingBySession =
            ConcurrentHashMap<String, List<ChatItem.Thinking>>()
        private val localWorkingChatIds: MutableSet<String> =
            Collections.newSetFromMap(ConcurrentHashMap())
        private val localWorkingSinceMs = ConcurrentHashMap<String, Long>()
        /** Corrupt-owner ids already surfaced this process (H6). */
        @Volatile
        private var corruptNoticeShownFor: Set<String> = emptySet()
        @Volatile
        private var voiceSessionId: String = ""
        @Volatile
        private var callRequestSessionId: String = ""
        private val lastKnownKeyCount = AtomicInteger(-1)
        /** Last service job id the collector saw running: a denial
         *  clears only when a DIFFERENT job starts (M10), even if
         *  the collector was stopped across the restart. */
        @Volatile
        private var lastSeenRunningJobId: String? = null
        /** Confirmation queue toasts already shown (session|tool|turn). */
        private val confirmationQueueToasted: MutableSet<String> =
            Collections.newSetFromMap(ConcurrentHashMap())
    }
}
