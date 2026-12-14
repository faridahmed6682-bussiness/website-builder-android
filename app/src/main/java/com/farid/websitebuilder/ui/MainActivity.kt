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
import android.os.Looper
import android.speech.RecognizerIntent
import android.view.Gravity
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.EditText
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
import com.farid.websitebuilder.agents.SliceStatus
import com.farid.websitebuilder.auth.SiteClient
import com.farid.websitebuilder.bg.AgentWorkService
import com.farid.websitebuilder.bg.LiveCallService
import com.farid.websitebuilder.bg.NotificationPermission
import com.farid.websitebuilder.bg.PushTokenRegistrar
import com.farid.websitebuilder.health.HealthScheduler
import com.farid.websitebuilder.health.HealthUi
import com.farid.websitebuilder.net.RenderWake
import com.farid.websitebuilder.net.RenderWakeState
import com.farid.websitebuilder.bg.PendingTurnStore
import com.farid.websitebuilder.browser.BrowserFragment
import com.farid.websitebuilder.browser.CookieVault
import com.farid.websitebuilder.chat.ChatSync
import com.farid.websitebuilder.chat.ChatWorkspaceStore
import com.farid.websitebuilder.chat.ProjectFiles
import com.farid.websitebuilder.chat.SessionStore
import com.farid.websitebuilder.chat.ToolConfirmationHandler
import com.farid.websitebuilder.chat.ToolConfirmationRequest
import com.farid.websitebuilder.connectors.ConnectorConfig
import com.farid.websitebuilder.connectors.ConnectorOAuth
import com.farid.websitebuilder.connectors.ConnectorStore
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.App
import com.farid.websitebuilder.core.MessageRole
import com.farid.websitebuilder.core.Prefs
import com.farid.websitebuilder.core.Session
import com.farid.websitebuilder.core.Wiring
import com.farid.websitebuilder.keys.KeyStore
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.CancellationException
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
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume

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
    private lateinit var btnSend: Button
    private lateinit var tvStatus: TextView
    private lateinit var tvTitle: TextView
    private lateinit var avatarHeader: AvatarView

    /** Drawer side menu (installed in setupDrawer, replaces old panel). */
    private var sideMenu: SideMenuView? = null

    /** "Is working" bottom sheet, while open (header avatar tap). */
    private var workingPanel: WorkingPanelHandle? = null

    // Field, so the photo-picker launcher registers before STARTED.
    private val avatarPicker = AvatarPickerController(this) {
        refreshAvatars()
    }

    // Google account picker for Firebase sign-in (WorkingPanel identity
    // tab). Field, so the launcher registers before STARTED.
    private val signInLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result -> onSignInResult(result.data) }

    /** Unsent composer text per chat session, persisted per session id
     *  in ui prefs (drafts_json) so process death / theme recreate
     *  loses no chat's draft and never bleeds one chat's text into
     *  another. Attachment chips stay in-memory only: AttachmentPicker
     *  exposes no bucket snapshot to persist (known gap). */
    private val composerDrafts = mutableMapOf<String, String>()
    private var draftSaveJob: Job? = null

    /** Mode per chat session, persisted (modes_json). */
    private val modeBySession = mutableMapOf<String, String>()
    private var paintModes: (() -> Unit)? = null

    /** Chats deleted here: late events / merges must not resurrect
     *  them. Persisted so a kill mid-delete still retries the
     *  ChatSync tombstone + workspace delete on next launch. */
    private val deletedSessionIds = mutableSetOf<String>()

    /** UI-only empty chats the store does not know yet; sessions-changed
     *  merges keep only these, so a chat deleted elsewhere stays gone. */
    private val uiOnlySessionIds = mutableSetOf<String>()

    /** Tool-step cards per chat, kept across chat switches in-process
     *  (current chat's also ride saved-instance state). */
    private val toolStepsBySession =
        mutableMapOf<String, List<ChatItem.ToolStep>>()

    /** In-memory prefs message cache per chat (write-through, debounced). */
    private val messageCache =
        mutableMapOf<String, MutableList<ChatItem.Message>>()
    private var cacheSaveJob: Job? = null

    /** Last SessionStore list read off the main thread; drawer/panel
     *  providers serve this instead of reading disk per refresh. */
    @Volatile
    private var cachedStoredSessions: List<Session> = emptyList()

    /** Project folder path per chat, resolved off the main thread. */
    private val projectPathCache = mutableMapOf<String, String>()

    /** Generation guard for async message loads (fast chat switching). */
    private var loadGeneration = 0

    /** Dialogs this activity showed; dismissed in onDestroy so a
     *  recreate never leaks a window bound to a dead activity. */
    private val openDialogs = mutableListOf<AlertDialog>()

    /** Serialises confirmation dialogs (chat + live call turns). */
    private val confirmationMutex = Mutex()

    /**
     * Confirmer for destructive/external agent tools (audit C1),
     * registered in Wiring for this activity's lifetime. Fail
     * closed: not resumed (background-service turn, screen off,
     * another app in front), dismissal, destroy and the engine's
     * timeout all deny — the tool result tells the model honestly
     * instead of the action running unseen.
     */
    private val confirmationHandler = ToolConfirmationHandler { request ->
        confirmationMutex.withLock { confirmToolAction(request) }
    }

    /** Last observed stored-key count; -1 = not observed yet. */
    @Volatile
    private var lastKnownKeyCount = -1

    /** Uid the hosted browser fragment's cookie vault is keyed by. */
    private var browserUid: String = "local"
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

    /** Chats with a turn sent from here not yet confirmed finished
     *  (covers the gap before the service state flow catches up and
     *  turns queued behind another chat's). */
    private val localWorkingChatIds = mutableSetOf<String>()

    // লাইভ কল অবস্থা। কল UI: উপরের বারে শুধু 📞 আইকন (btnCallTop);
    // ট্যাপে ফুল-স্ক্রিন CallPanel খোলে, বড় পিন-প্যানেল ডিফল্টে লুকানো।
    private var callPanel: CallPanel? = null
    private var callActive = false
    private var callMuted = false
    private var callStartedAtMs = 0L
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
    private var previewFragment: PreviewFragment? = null
    private var browserFragment: BrowserFragment? = null
    private var activityFeed: ActivityFeedView? = null

    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }

    private val notificationPermissionLauncher =
        NotificationPermission.register(this) { }

    private val eventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent ?: return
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
        lastNightMode = resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK
        setContentView(R.layout.activity_main)

        drawer = findViewById(R.id.drawerLayout)
        tabLayout = findViewById(R.id.tabLayout)
        rvChat = findViewById(R.id.rvChat)
        emptyChat = findViewById(R.id.emptyChat)
        etComposer = findViewById(R.id.etComposer)
        btnSend = findViewById(R.id.btnSend)
        tvStatus = findViewById(R.id.tvStatus)
        tvTitle = findViewById(R.id.tvTitle)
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
            currentTab = when (Prefs.get(this).lastTab) {
                Prefs.TAB_PREVIEW -> TAB_PREVIEW
                Prefs.TAB_ARTIFACTS -> TAB_FILES
                Prefs.TAB_BROWSER -> TAB_BROWSER
                else -> TAB_CHAT
            }
        }
        setupChat()
        setupDrawer()
        setupTabs()
        setupModes()
        setupComposer()
        setupLiveCallPanel()
        registerEventReceiver()
        observeServiceStates()
        setupStartupServices()
        setupBackPress()
        // 📞 আইকন (btnCallTop) + ফুল-স্ক্রিন কল স্ক্রিন। setupBackPress()-এর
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
        // OAuth deep link only on a fresh launch: on recreation the same
        // intent returns, but its code/state are already consumed.
        handleLaunchIntent(intent, freshLaunch = savedInstanceState == null)
        selectSession(currentSessionId, closeDrawer = false)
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
            chatAdapter.toolSteps().forEach { step ->
                steps.put(
                    JSONObject()
                        .put("id", step.id)
                        .put("title", step.title)
                        .put("detail", step.detail)
                        .put("status", step.status.name)
                )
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
                        id = obj.optString("id"),
                        title = obj.optString("title"),
                        detail = obj.optString("detail"),
                        status = runCatching {
                            ChatItem.ToolStatus.valueOf(obj.optString("status"))
                        }.getOrDefault(ChatItem.ToolStatus.INFO),
                    )
                )
            }
            if (steps.isNotEmpty() && currentSessionId.isNotBlank()) {
                toolStepsBySession[currentSessionId] = steps
            }
        }
    }

    /** Drafts/modes/deleted/ui-only sets from ui prefs. */
    private fun loadPersistedUiState() {
        runCatching {
            val drafts = JSONObject(prefs.getString(KEY_DRAFTS, "{}") ?: "{}")
            drafts.keys().forEach { id ->
                drafts.optString(id).takeIf { it.isNotEmpty() }
                    ?.let { composerDrafts[id] = it }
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

    private fun persistDrafts() {
        val obj = JSONObject()
        composerDrafts.forEach { (id, text) -> obj.put(id, text) }
        prefs.edit().putString(KEY_DRAFTS, obj.toString()).apply()
    }

    private fun persistModes() {
        val obj = JSONObject()
        modeBySession.forEach { (id, mode) -> obj.put(id, mode) }
        prefs.edit().putString(KEY_MODES, obj.toString()).apply()
    }

    private fun persistSessionSets() {
        prefs.edit()
            .putStringSet(KEY_DELETED, deletedSessionIds.toSet())
            .putStringSet(KEY_UI_ONLY, uiOnlySessionIds.toSet())
            .apply()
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
                    hideChipJob?.cancel()
                    if (state is RenderWakeState.Ready) {
                        hideChipJob = launch {
                            delay(3_000)
                            if (RenderWake.state.value == state) {
                                wakeChip.visibility = View.GONE
                            }
                        }
                    }
                }
            }
        }
        // One-time-per-process startup work must not re-run on every
        // recreation (theme flip, font-scale change).
        if (!startupServicesDone) {
            startupServicesDone = true
            PushTokenRegistrar.registerCurrentToken(this)
            runCatching {
                com.farid.websitebuilder.health.HealthStore(this).load()
            }
            HealthScheduler.schedule(this)
            NotificationPermission.maybeRequestOnce(
                this, notificationPermissionLauncher,
            )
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
        // Browser controller may have been recreated while stopped.
        browserFragment?.controller?.let { registerBrowserController(it) }
    }

    override fun onResume() {
        super.onResume()
        if (eventsMissedWhileStopped) {
            eventsMissedWhileStopped = false
            refreshStoredSessionsAsync()
            if (currentSessionId.isNotBlank()) {
                loadMessagesAsync(currentSessionId)
            }
        }
        // Avatar/name may have changed elsewhere (panel, settings).
        if (::avatarHeader.isInitialized) refreshAvatars()
        sideMenu?.refresh()
        // Returning from system app settings (permissions tab) or the
        // photo picker: re-read panel state instead of showing stale
        // permission/identity rows.
        if (workingPanel?.isShowing == true) workingPanel?.refresh()
        checkKeyCountForHealth()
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
        // Unsent composer text survives process death, bound to its
        // chat. The old single unbound slot is cleared so it can
        // never restore one chat's text into another.
        if (::etComposer.isInitialized) {
            stashComposerDraft()
            persistDrafts()
            Prefs.get(this).unsentDraft = ""
        }
        super.onPause()
    }

    override fun onDestroy() {
        // No dialog may outlive the activity (recreate leak).
        openDialogs.forEach { runCatching { it.dismiss() } }
        openDialogs.clear()
        runCatching { workingPanel?.dismiss() }
        registeredBrowserController?.let { Wiring.unregisterBrowser(it) }
        registeredBrowserController = null
        if (Wiring.confirmationHandler === confirmationHandler) {
            Wiring.confirmationHandler = null
        }
        timerHandler.removeCallbacks(timerTick)
        try {
            unregisterReceiver(eventReceiver)
        } catch (_: IllegalArgumentException) {
            // আগেই unregister হয়ে থাকলে কিছু করার নেই।
        }
        super.onDestroy()
    }

    // ------------------------------------------------------------------ চ্যাট

    private fun setupChat() {
        chatAdapter = ChatAdapter(onOption = { option ->
            if (currentSessionId in localWorkingChatIds ||
                runningChatId == currentSessionId
            ) {
                // Never lose the tapped answer: park it in the
                // composer/draft so it can be sent when free.
                etComposer.setText(option)
                etComposer.setSelection(option.length)
                composerDrafts[currentSessionId] = option
                persistDrafts()
                toast("আগের কাজটি শেষ হলে পাঠান — উত্তরটি লেখার ঘরে রাখা আছে।")
            } else {
                sendUserText(option)
            }
        })
        rvChat.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        rvChat.adapter = chatAdapter
        setupActivityFeed()
    }

    /**
     * Delegate slice checklist pinned above the chat list (W1): hidden
     * until a delegate_slices batch runs, then fed live from
     * [Wiring.sliceStates]. Built in code so the layout file is
     * untouched; the feed scrolls internally past ~38% of the page.
     */
    private fun setupActivityFeed() {
        val pageChat = findViewById<FrameLayout>(R.id.pageChat)
        val feed = ActivityFeedView(this)
        activityFeed = feed
        val feedScroll = ScrollView(this).apply {
            visibility = View.GONE
            setBackgroundColor(
                ContextCompat.getColor(this@MainActivity, R.color.surface)
            )
            addView(
                feed,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        // Re-parent chat list + empty state under a column: feed on
        // top, chat below. Their layout params are rebuilt to match.
        pageChat.removeView(rvChat)
        pageChat.removeView(emptyChat)
        val chatFrame = FrameLayout(this).apply {
            addView(
                rvChat,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            addView(
                emptyChat,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                feedScroll,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (resources.displayMetrics.heightPixels * 0.38f).toInt(),
                ),
            )
            addView(
                chatFrame,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
                ),
            )
        }
        pageChat.addView(
            column,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        // Cap the feed at 38% of the *column* (not the display): with
        // the keyboard open the column shrinks (adjustResize) but
        // displayMetrics.heightPixels does not, so a display-based
        // height would squeeze the chat to zero.
        column.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val target = ((bottom - top) * 0.38f).toInt()
            val lp = feedScroll.layoutParams
            if (target > 0 && lp.height != target) {
                lp.height = target
                feedScroll.layoutParams = lp
            }
        }
        var hideJob: kotlinx.coroutines.Job? = null
        var tickerJob: kotlinx.coroutines.Job? = null
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
            Wiring.sliceStates.collect { states ->
                // Elapsed-time ticker only while a slice actually runs
                // (was a perpetual 1s wakeup for the activity's life).
                val anyRunning = states.any {
                    it.status == SliceStatus.RUNNING ||
                        it.status == SliceStatus.MERGING
                }
                if (anyRunning && tickerJob?.isActive != true) {
                    tickerJob = launch {
                        while (isActive) {
                            delay(1000)
                            feed.tick()
                        }
                    }
                } else if (!anyRunning) {
                    tickerJob?.cancel()
                    tickerJob = null
                }
                hideJob?.cancel()
                feedScroll.visibility =
                    if (states.isEmpty()) View.GONE else View.VISIBLE
                if (states.isNotEmpty()) feed.submitSlices(states)
                // Finished checklist lingers a minute for reading,
                // then gives the chat its space back.
                if (states.isNotEmpty() && states.all { it.status.isTerminal }) {
                    hideJob = launch {
                        delay(60_000)
                        if (Wiring.sliceStates.value == states) {
                            feedScroll.visibility = View.GONE
                        }
                    }
                }
            }
            }
        }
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
        val wasNearBottom = run {
            val lm = rvChat.layoutManager as? LinearLayoutManager
            val lastVisible = lm?.findLastVisibleItemPosition() ?: -1
            lastVisible >= chatAdapter.itemCount - 3
        }
        chatAdapter.add(item)
        refreshEmptyState()
        if (wasNearBottom || item is ChatItem.Message &&
            item.role == ChatItem.Role.USER
        ) {
            rvChat.scrollToPosition(chatAdapter.itemCount - 1)
        }
        if (persist && item is ChatItem.Message) persistMessage(item)
    }

    private fun refreshEmptyState() {
        emptyChat.visibility = if (chatAdapter.isEmpty) View.VISIBLE else View.GONE
    }

    /**
     * Send one user turn. With attachments, [attachmentPromptNote] is
     * appended to the text the agent receives (project-relative paths
     * of the copied files) while [attachmentDisplayNote] is the short
     * form shown in the user's bubble. Attachment-only sends (no typed
     * text) get a default Bengali line so the turn is never blank.
     */
    private fun sendUserText(
        raw: String,
        attachmentPromptNote: String = "",
        attachmentDisplayNote: String = "",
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
            toast("এই চ্যাটের আগের কাজটি শেষ হলে আবার পাঠান।")
            return
        }
        // Sent text must never reappear as a draft after a kill.
        // (Option sends can leave unrelated composer text: keep it.)
        if (!::etComposer.isInitialized || etComposer.text.isBlank() ||
            etComposer.text.toString().trim() == text
        ) {
            composerDrafts.remove(currentSessionId)
            persistDrafts()
        }
        Prefs.get(this).unsentDraft = ""

        val baseText = text.ifEmpty { "এই সংযুক্ত ফাইলটা দেখুন।" }
        val displayText = baseText + attachmentDisplayNote
        val promptText = baseText + attachmentPromptNote
        appendItem(
            ChatItem.Message(
                id = UUID.randomUUID().toString(),
                role = ChatItem.Role.USER,
                text = displayText,
            )
        )
        // প্রথম বার্তা দিয়ে সেশনের নাম হয়।
        sessions.firstOrNull { it.id == currentSessionId }?.let { session ->
            if (session.title == DEFAULT_SESSION_TITLE) {
                session.title = baseText.take(40)
            }
            session.updatedAt = System.currentTimeMillis()
            saveSessions()
            sideMenu?.refresh()
            tvTitle.text = session.title
        }
        localWorkingChatIds.add(currentSessionId)
        refreshWorkingUi()
        // AgentWorkService শুধু job_id/chat_id নেয়, payload নেয় না — তাই
        // লেখাটা আগে core/App-এর ব্রিজে জমা রাখি (broadcast-এর delivery
        // সার্ভিস শুরুর সঙ্গে race করতে পারে, সরাসরি stash পারে না)।
        App.stashPendingTurn(currentSessionId, promptText, currentMode)
        sendBroadcast(
            Intent(ACTION_SEND_MESSAGE)
                .setPackage(packageName)
                .putExtra(EXTRA_SESSION_ID, currentSessionId)
                .putExtra(EXTRA_TEXT, promptText)
                .putExtra(EXTRA_MODE, currentMode)
        )
        val sent = startAgentService(
            Intent(ACTION_AGENT_START)
                .putExtra(EXTRA_JOB_ID, UUID.randomUUID().toString())
                .putExtra(EXTRA_CHAT_ID, currentSessionId)
                .putExtra(EXTRA_LABEL, displayText.take(60))
                .putExtra(EXTRA_SESSION_ID, currentSessionId)
                .putExtra(EXTRA_TEXT, promptText)
                .putExtra(EXTRA_MODE, currentMode)
        )
        if (!sent) {
            // The persisted pending turn must not run later behind
            // the user's back (they were told to re-send). The
            // in-memory stash in App has no clear API; a re-send
            // overwrites it, and the persisted copy is cleared here.
            PendingTurnStore.clear(this, currentSessionId)
            localWorkingChatIds.remove(currentSessionId)
            refreshWorkingUi()
            appendItem(
                ChatItem.Message(
                    id = UUID.randomUUID().toString(),
                    role = ChatItem.Role.ERROR,
                    text = "সহকারীর ব্যাকগ্রাউন্ড সার্ভিস এখনো চালু হয়নি — " +
                        "বার্তাটি এই চ্যাটে রাখা আছে, সার্ভিস এলে আবার পাঠান।",
                )
            )
        }
    }

    private fun onAgentEvent(intent: Intent) {
        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID)
        if (!sessionId.isNullOrBlank() && sessionId in deletedSessionIds) {
            return // deleted chat: never resurrect it in the UI
        }
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            // No UI mutation / toasts off-screen; reload on resume.
            eventsMissedWhileStopped = true
            if (intent.getStringExtra(EXTRA_TYPE) in setOf("done", "error")) {
                sessionId?.let { localWorkingChatIds.remove(it) }
            }
            return
        }
        if (!sessionId.isNullOrBlank() && sessionId != currentSessionId) {
            // অন্য সেশনের ঘটনা: বর্তমান চ্যাটে ঢোকাই না; অবস্থা শুধু
            // প্যাসিভ লেবেল, এই চ্যাটের Send/Stop বদলায় না।
            when (intent.getStringExtra(EXTRA_TYPE)) {
                "done", "error" -> {
                    localWorkingChatIds.remove(sessionId)
                    refreshWorkingUi()
                }
                else -> {
                    if (!agentWorking) tvStatus.text = "অন্য চ্যাটে কাজ চলছে"
                }
            }
            return
        }
        when (intent.getStringExtra(EXTRA_TYPE)) {
            // লাইভ কলে বলা কথা (core/App-এর listener পাঠায়)।
            "user" -> {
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
                        )
                    )
                }
            }
            "tool" -> {
                chatAdapter.upsertToolStep(
                    ChatItem.ToolStep(
                        id = intent.getStringExtra(EXTRA_STEP_ID)
                            ?: UUID.randomUUID().toString(),
                        title = intent.getStringExtra(EXTRA_TITLE)
                            ?: intent.getStringExtra(EXTRA_TEXT)
                            ?: "কাজ চলছে…",
                        detail = intent.getStringExtra(EXTRA_DETAIL).orEmpty(),
                        status = when (intent.getStringExtra(EXTRA_STATUS)) {
                            "done" -> ChatItem.ToolStatus.DONE
                            "failed", "error" -> ChatItem.ToolStatus.FAILED
                            "info" -> ChatItem.ToolStatus.INFO
                            else -> ChatItem.ToolStatus.RUNNING
                        },
                    )
                )
                refreshEmptyState()
                scrollChatToBottomIfNear()
            }
            "error" -> {
                localWorkingChatIds.remove(currentSessionId)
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
            }
            "done" -> {
                localWorkingChatIds.remove(currentSessionId)
                refreshWorkingUi()
                tvStatus.text = getString(R.string.agent_done)
                previewFragment?.refresh()
                refreshFilesFragment()
            }
            "status" -> {
                tvStatus.text = intent.getStringExtra(EXTRA_TEXT)
                    ?: intent.getStringExtra(EXTRA_STATUS)
                    ?: getString(R.string.agent_working)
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
        val currentRunning = runningChatId == currentSessionId ||
            currentSessionId in localWorkingChatIds
        val otherRunning = (runningChatId != null &&
            runningChatId != currentSessionId) ||
            localWorkingChatIds.any { it != currentSessionId }
        agentWorking = currentRunning
        if (::avatarHeader.isInitialized) {
            avatarHeader.isWorking = currentRunning || otherRunning
        }
        if (::btnSend.isInitialized) {
            btnSend.text = getString(
                if (currentRunning) R.string.stop else R.string.send,
            )
            btnSend.contentDescription = btnSend.text
        }
        if (::tvStatus.isInitialized) {
            tvStatus.text = when {
                currentRunning -> serviceStatus?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.agent_working)
                otherRunning -> "অন্য চ্যাটে কাজ চলছে"
                serviceStatus != null -> serviceStatus
                else -> tvStatus.text
            }
        }
    }

    // ------------------------------------------------------------------ ড্রয়ার / সেশন

    private fun setupDrawer() {
        findViewById<Button>(R.id.btnMenu).setOnClickListener {
            sideMenu?.refresh()
            drawer.openDrawer(Gravity.START)
        }
        // Rich side menu replaces the panel's old children (the old
        // btnNewChat/rvSessions list is gone after this, so nothing
        // wires or notifies a detached adapter any more). WhatsApp
        // hook stays null: no integration exists yet, so the row
        // explains that honestly.
        sideMenu = SideMenu.installInto(
            findViewById(R.id.drawerPanel),
            SideMenuCallbacks(
                onOpenConnectors = {
                    drawer.closeDrawer(Gravity.START)
                    tabLayout.getTabAt(TAB_CONNECTORS)?.select()
                },
                onOpenChat = { session ->
                    ensureUiSession(session)
                    selectSession(session.id, closeDrawer = true)
                    tabLayout.getTabAt(TAB_CHAT)?.select()
                },
                onNewChat = { space -> newSession(space) },
                onSettings = {
                    drawer.closeDrawer(Gravity.START)
                    showSettingsDialog()
                },
                onDeleteChat = { session -> deleteSession(session.id) },
            ),
            sessionsProvider = {
                // Store rows first (projectId/preview/running), then
                // UI-only empty chats the store does not know yet.
                val stored = cachedStoredSessions
                val uiOnly = sessions.map { ui ->
                    Session(
                        id = ui.id,
                        title = ui.title,
                        updatedAtMs = ui.updatedAt,
                    )
                }
                (stored + uiOnly).distinctBy { it.id }
            },
            currentSessionIdProvider = { currentSessionId },
        )
    }

    /**
     * Old drawer-empty label is replaced by the side menu; every
     * sessions-changed call site now just refreshes the menu.
     */
    private fun refreshDrawerEmpty() {
        sideMenu?.refresh()
    }

    /** Make sure a SessionStore chat exists in the UI session list. */
    private fun ensureUiSession(session: Session) {
        uiOnlySessionIds.remove(session.id)
        if (sessions.none { it.id == session.id }) {
            sessions.add(
                0,
                UiSession(
                    id = session.id,
                    title = session.title.ifBlank { DEFAULT_SESSION_TITLE },
                    updatedAt = session.updatedAtMs,
                ),
            )
            saveSessions()
        }
    }

    /**
     * Side-menu settings gear. There is no standalone settings screen,
     * so the gear must not silently land on the Keys tab (it did):
     * offer every real settings surface and route to it.
     */
    private fun showSettingsDialog() {
        val entries = arrayOf(
            "API কী",
            "কানেক্টর",
            "সহকারীর ছবি বদলান",
            "সহকারীর নাম ও পরিচয়",
            "অনুমতি",
            "ফ্রি মডেল লেন",
            "API স্বাস্থ্য পরীক্ষা",
            "থিম (লাইট / ডার্ক)",
            "অ্যাপ সেটিংস (ফোনের)",
        )
        trackDialog(AlertDialog.Builder(this)
            .setTitle("সেটিংস")
            .setItems(entries) { _, which ->
                when (which) {
                    0 -> tabLayout.getTabAt(TAB_KEYS)?.select()
                    1 -> tabLayout.getTabAt(TAB_CONNECTORS)?.select()
                    2 -> avatarPicker.showDialog()
                    3 -> showWorkingPanel(WorkingTab.IDENTITY)
                    4 -> showWorkingPanel(WorkingTab.PERMISSIONS)
                    5 -> showFreeLanesDialog()
                    6 -> runCatching {
                        HealthUi.showDialog(supportFragmentManager)
                    }.onFailure { toast("স্বাস্থ্য পরীক্ষা খোলা যায়নি") }
                    7 -> showThemeDialog()
                    8 -> runCatching {
                        startActivity(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", packageName, null),
                            )
                        )
                    }.onFailure { toast("সেটিংস খোলা যায়নি") }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show())

    }

    /**
     * Free-lane opt-in for signed-in users with their own keys
     * (Prefs.freeLanesEnabled had readers but no writer, so it was
     * permanently off). Keyless use is unaffected either way.
     */
    private fun showFreeLanesDialog() {
        val prefs = Prefs.get(this)
        val labels = arrayOf(
            "বন্ধ — শুধু আমার নিজের কী",
            "চালু — ফ্রি লেনও ব্যবহার হবে",
        )
        trackDialog(
            AlertDialog.Builder(this)
                .setTitle("ফ্রি মডেল লেন")
                .setSingleChoiceItems(
                    labels,
                    if (prefs.freeLanesEnabled) 1 else 0,
                ) { dialog, which ->
                    prefs.freeLanesEnabled = which == 1
                    dialog.dismiss()
                    toast(
                        if (which == 1) {
                            "ফ্রি লেন চালু হয়েছে। কিছু ফ্রি লেন প্রম্পটে " +
                                "প্রশিক্ষণ নিতে পারে — উত্তরে লেবেল থাকবে।"
                        } else {
                            "ফ্রি লেন বন্ধ হয়েছে।"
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
    ): Boolean {
        if (isFinishing || isDestroyed ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        ) {
            return false
        }
        return withContext(Dispatchers.Main) {
            // Re-check on the main thread: the activity may have
            // left the foreground while this was queued.
            if (isFinishing || isDestroyed ||
                !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            ) {
                return@withContext false
            }
            suspendCancellableCoroutine { cont ->
                val message = buildString {
                    append("সহকারী এই কাজটি করতে চায়:")
                    append("\n\n")
                    append(request.summary)
                    if (request.detail.isNotBlank() &&
                        request.detail != request.summary
                    ) {
                        append("\n")
                        append(request.detail)
                    }
                    if (request.spoken) {
                        append("\n\n(লাইভ কল থেকে আসা নির্দেশ)")
                    }
                    append("\n\nচালাবেন? না বললে কাজটি হবে না।")
                }
                val dialog = AlertDialog.Builder(this@MainActivity)
                    .setTitle("অনুমতি দরকার")
                    .setMessage(message)
                    .setPositiveButton("হ্যাঁ, চালান") { _, _ ->
                        if (cont.isActive) cont.resume(true)
                    }
                    .setNegativeButton("না, চালাবেন না") { _, _ ->
                        if (cont.isActive) cont.resume(false)
                    }
                    .setOnCancelListener {
                        if (cont.isActive) cont.resume(false)
                    }
                    .create()
                dialog.setOnDismissListener {
                    openDialogs.remove(dialog)
                    if (cont.isActive) cont.resume(false)
                }
                openDialogs.add(dialog)
                cont.invokeOnCancellation {
                    // Engine timeout / turn stopped: close the card
                    // so it cannot be approved after the fact.
                    runOnUiThread { runCatching { dialog.dismiss() } }
                }
                runCatching { dialog.show() }.onFailure {
                    openDialogs.remove(dialog)
                    if (cont.isActive) cont.resume(false)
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
            val previous = lastKnownKeyCount
            lastKnownKeyCount = count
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
        val labels = arrayOf("ফোনের সেটিং অনুযায়ী", "লাইট", "ডার্ক")
        val modes = intArrayOf(
            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
            AppCompatDelegate.MODE_NIGHT_NO,
            AppCompatDelegate.MODE_NIGHT_YES,
        )
        val current = getSharedPreferences(THEME_PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_THEME_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        trackDialog(AlertDialog.Builder(this)
            .setTitle("থিম")
            .setSingleChoiceItems(labels, modes.indexOf(current)) { dialog, which ->
                getSharedPreferences(THEME_PREFS, Context.MODE_PRIVATE)
                    .edit().putInt(KEY_THEME_MODE, modes[which]).apply()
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
        workingPanel = WorkingPanel.show(
            this,
            WorkingPanelHooks(
                onEditAvatarClick = { avatarPicker.showDialog() },
                onIdentityChanged = { refreshAvatars() },
                sessionsProvider = {
                    // Same merge as the side menu, so UI-only empty
                    // chats also appear in the panel's History tab.
                    val stored = cachedStoredSessions
                    val uiOnly = sessions.map { ui ->
                        Session(
                            id = ui.id,
                            title = ui.title,
                            updatedAtMs = ui.updatedAt,
                        )
                    }
                    (stored + uiOnly).distinctBy { it.id }
                },
                onSignInClick = { startSignIn() },
                onSignOutClick = { startSignOut() },
                currentSessionId = { currentSessionId },
                liveToolSteps = {
                    chatAdapter.snapshot()
                        .filterIsInstance<ChatItem.ToolStep>()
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
                    tabLayout.getTabAt(TAB_BROWSER)?.select()
                },
                cookieVaultUid = currentUid(),
                onSessionClick = { sessionId ->
                    val stored = cachedStoredSessions
                        .firstOrNull { it.id == sessionId }
                    if (stored != null) ensureUiSession(stored)
                    selectSession(sessionId, closeDrawer = true)
                    tabLayout.getTabAt(TAB_CHAT)?.select()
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
            toast("এই বিল্ডে Google সাইন ইন সেটআপ করা নেই।")
            return
        }
        runCatching { signInLauncher.launch(intent) }
            .onFailure { toast("সাইন ইন খোলা গেল না — আবার চেষ্টা করুন।") }
    }

    /** Signed-in uid for per-account stores; "local" signed-out. */
    private fun currentUid(): String =
        runCatching { WorkingPanel.auth(this).currentUser()?.uid }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: "local"

    /** Account-picker result: Firebase session, then site pairing.
     *  Runs on the process scope: activity death mid-exchange must
     *  not cancel completion after the auth code was consumed. */
    private fun onSignInResult(data: Intent?) {
        val auth = WorkingPanel.auth(this)
        val appContext = applicationContext
        appScope.launch {
            auth.handleSignInResult(data).fold(
                onSuccess = { user ->
                    val prefs = Prefs.get(this@MainActivity)
                    prefs.accountEmail = user.email.orEmpty()
                    prefs.accountDisplayName = user.displayName.orEmpty()
                    // Hand the Firebase ID token to the site so this
                    // device keeps its pairing (AuthManager contract).
                    // Best-effort: Firebase sign-in already succeeded,
                    // a site/network failure must not undo it.
                    val paired = try {
                        val token = auth.idToken()
                        if (token == null) false
                        else SiteClient(this@MainActivity).signIn(token)
                            .pairingStored
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        false
                    }
                    // Fresh sign-in: pull this account's cloud chats
                    // now, not only at next process start; register
                    // the push token under the new account; re-key
                    // the browser cookie vault to this uid.
                    runCatching {
                        ChatSync(appContext).restoreAll()
                    }
                    PushTokenRegistrar.registerCurrentToken(appContext)
                    withContext(Dispatchers.Main) {
                        if (isFinishing || isDestroyed) return@withContext
                        toast(
                            if (paired) "সাইন ইন হয়েছে ✓"
                            else "সাইন ইন হয়েছে — সাইটের সঙ্গে যুক্ত করা যায়নি, " +
                                "ইন্টারনেট দেখে আবার চেষ্টা করুন।"
                        )
                        rehostBrowserIfUidChanged()
                        refreshStoredSessionsAsync()
                        workingPanel?.refresh()
                        sideMenu?.refresh()
                    }
                },
                onFailure = { error ->
                    withContext(Dispatchers.Main) {
                        if (isFinishing || isDestroyed) return@withContext
                        // Backing out of the picker is not an error.
                        if (error.message != "Sign-in was cancelled.") {
                            toast("সাইন ইন ব্যর্থ: ${error.message}")
                        }
                        workingPanel?.refresh()
                    }
                },
            )
        }
    }

    /** Identity-tab sign-out: push device doc, cookie jar, Firebase,
     *  site pairing, saved account. Process scope so activity death
     *  cannot leave account state half-cleared. */
    private fun startSignOut() {
        val appContext = applicationContext
        val uid = currentUid().takeIf { it != "local" }
        appScope.launch {
            // Before Firebase sign-out, while rules still see the user.
            PushTokenRegistrar.unregisterCurrentDevice(appContext, uid)
            // Runtime cookie jar out; encrypted vault stays for the
            // same uid's next sign-in.
            if (uid != null) {
                runCatching { CookieVault(appContext, uid).clearRuntimeJar() }
            }
            WorkingPanel.auth(appContext).signOut()
            runCatching { SiteClient(appContext).clearPairing() }
            val prefs = Prefs.get(appContext)
            prefs.clearAccount()
            prefs.unsentDraft = ""
            withContext(Dispatchers.Main) {
                composerDrafts.clear()
                persistDrafts()
                if (::etComposer.isInitialized) etComposer.text.clear()
                if (isFinishing || isDestroyed) return@withContext
                toast("সাইন আউট হয়েছে।")
                rehostBrowserIfUidChanged()
                workingPanel?.refresh()
                sideMenu?.refresh()
            }
        }
    }

    private fun refreshAvatars() {
        val name = Prefs.get(this).assistantName
        if (::avatarHeader.isInitialized) avatarHeader.refresh(name)
        workingPanel?.refreshAvatar()
        callPanel?.refreshAvatar()
    }

    /** Save the composer's current text under the open chat's id. */
    private fun stashComposerDraft() {
        if (!::etComposer.isInitialized) return
        // Only for a chat that still exists (not a just-deleted one).
        if (sessions.none { it.id == currentSessionId }) return
        val text = etComposer.text.toString()
        if (text.isEmpty()) composerDrafts.remove(currentSessionId)
        else composerDrafts[currentSessionId] = text
        persistDrafts()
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
        if (space == null) {
            uiOnlySessionIds.add(session.id)
            persistSessionSets()
        } else {
            // Create the store row off the main thread under the
            // same id the UI already selected.
            val appContext = applicationContext
            appScope.launch {
                runCatching {
                    SessionStore(appContext).upsertSession(
                        Session(
                            id = session.id,
                            title = DEFAULT_SESSION_TITLE,
                            projectId = space.id,
                            updatedAtMs = session.updatedAt,
                        )
                    )
                }
                withContext(Dispatchers.Main) {
                    refreshStoredSessionsAsync()
                    sideMenu?.refresh()
                }
            }
        }
        saveSessions()
        refreshDrawerEmpty()
        selectSession(session.id, closeDrawer = true)
        tabLayout.getTabAt(TAB_CHAT)?.select()
    }

    private fun selectSession(sessionId: String, closeDrawer: Boolean) {
        val session = sessions.firstOrNull { it.id == sessionId }
            ?: sessions.firstOrNull()
        if (session == null) {
            newSession()
            return
        }
        val switching = session.id != currentSessionId
        if (switching) {
            // Per-chat composer: stash the outgoing chat's unsent
            // text, restore the incoming chat's (or clear).
            stashComposerDraft()
            if (::chatAdapter.isInitialized) {
                toolStepsBySession[currentSessionId] =
                    chatAdapter.toolSteps()
            }
            currentSessionId = session.id
            if (::etComposer.isInitialized) {
                val draft = composerDrafts[session.id].orEmpty()
                etComposer.setText(draft)
                etComposer.setSelection(etComposer.text.length)
            }
            // Per-chat mode + status/transcript: nothing leaks from
            // the previous chat. Call UI rebinds only if the call
            // belongs to the newly opened chat.
            restoreModeForSession(session.id)
            if (App.activeCallSessionId != session.id) {
                findViewById<TextView>(R.id.tvCallTranscript)
                    .visibility = View.GONE
            }
            refreshWorkingUi()
        }
        // Per-chat attachments: chips stash/restore with the chat.
        attachmentPicker?.switchChat(session.id)
        // Per-chat preview/files, resolved off the main thread.
        resolveProjectPathAsync(session.id)
        prefs.edit().putString(KEY_CURRENT_SESSION, currentSessionId)
            .apply()
        Prefs.get(this).activeSessionId = currentSessionId
        tvTitle.text = session.title
        loadMessagesAsync(session.id)
        refreshWorkingUi()
        if (closeDrawer) drawer.closeDrawer(Gravity.START)
    }

    /** Load + merge messages off the main thread; stale loads for a
     *  chat the user already left are dropped by generation. */
    private fun loadMessagesAsync(sessionId: String) {
        val generation = ++loadGeneration
        val appContext = applicationContext
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                loadMessages(appContext, sessionId)
            }
            if (generation != loadGeneration ||
                sessionId != currentSessionId || isDestroyed
            ) {
                return@launch
            }
            val steps = toolStepsBySession[sessionId].orEmpty()
            chatAdapter.submit(items + steps)
            refreshEmptyState()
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
                chatAdapter.itemCount > 0 ->
                    rvChat.scrollToPosition(chatAdapter.itemCount - 1)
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
     *  it in (store rows authoritative; UI-only empties kept). */
    private fun refreshStoredSessionsAsync() {
        val appContext = applicationContext
        lifecycleScope.launch {
            val stored = withContext(Dispatchers.IO) {
                runCatching {
                    SessionStore(appContext).listSessions()
                }.getOrDefault(emptyList())
            }
            if (isDestroyed) return@launch
            cachedStoredSessions = stored
            mergeStoredSessions(stored)
        }
    }

    private fun mergeStoredSessions(stored: List<Session>) {
        val storedUi = stored
            .filter { it.id !in deletedSessionIds }
            .map {
                UiSession(
                    id = it.id,
                    title = it.title.ifBlank { DEFAULT_SESSION_TITLE },
                    updatedAt = it.updatedAtMs,
                )
            }
        val storedIds = storedUi.map { it.id }.toSet()
        uiOnlySessionIds.removeAll(storedIds)
        val uiOnly = sessions.filter {
            (it.id in uiOnlySessionIds || it.id == currentSessionId) &&
                it.id !in storedIds && it.id !in deletedSessionIds
        }
        val merged = (storedUi + uiOnly)
            .sortedByDescending { it.updatedAt }
        if (merged.isEmpty()) return
        sessions.clear()
        sessions.addAll(merged)
        saveSessions()
        persistSessionSets()
        sideMenu?.refresh()
        if (sessions.none { it.id == currentSessionId }) {
            selectSession(sessions.first().id, closeDrawer = false)
        }
    }

    /**
     * Delete a chat everywhere: stop its running turn/call first (or
     * the engine's next append resurrects it), record a local
     * tombstone, then ChatSync.deleteChat (cloud tombstone) +
     * ChatWorkspaceStore.deleteWorkspace (draft/notes/project files)
     * off the main thread. The side menu confirms before calling.
     */
    private fun deleteSession(sessionId: String): Boolean {
        val existed = sessions.any { it.id == sessionId } ||
            cachedStoredSessions.any { it.id == sessionId }
        // Stop work for this chat before anything is deleted.
        if (runningChatId == sessionId ||
            sessionId in localWorkingChatIds
        ) {
            startAgentService(
                Intent(ACTION_AGENT_STOP)
                    .putExtra(EXTRA_SESSION_ID, sessionId)
            )
            localWorkingChatIds.remove(sessionId)
            if (runningChatId == sessionId) runningChatId = null
        }
        PendingTurnStore.clear(this, sessionId)
        if (App.activeCallSessionId == sessionId) {
            App.activeCallSessionId = null
            if (callActive) stopCall()
        }
        deletedSessionIds.add(sessionId)
        uiOnlySessionIds.remove(sessionId)
        sessions.removeAll { it.id == sessionId }
        cachedStoredSessions =
            cachedStoredSessions.filterNot { it.id == sessionId }
        composerDrafts.remove(sessionId)
        modeBySession.remove(sessionId)
        toolStepsBySession.remove(sessionId)
        messageCache.remove(sessionId)
        projectPathCache.remove(sessionId)
        attachmentPicker?.discardChat(sessionId)
        // commit(), not apply(): a kill before flush must not
        // resurrect the deleted chat or its draft.
        prefs.edit().remove(messagesKey(sessionId)).commit()
        persistDrafts()
        persistModes()
        persistSessionSets()
        saveSessions(commit = true)
        Prefs.get(this).unsentDraft = ""
        refreshDrawerEmpty()
        appScope.launch { deleteChatEverywhere(sessionId) }
        if (currentSessionId == sessionId) {
            currentSessionId = ""
            if (sessions.isEmpty()) newSession()
            else selectSession(sessions.first().id, closeDrawer = false)
        }
        refreshWorkingUi()
        return existed
    }

    /** Cloud tombstone + workspace/project delete; idempotent, also
     *  retried on launch for deletes a kill interrupted. */
    private suspend fun deleteChatEverywhere(sessionId: String) {
        val appContext = applicationContext
        withContext(Dispatchers.IO) {
            runCatching { ChatSync(appContext).deleteChat(sessionId) }
            runCatching {
                ChatWorkspaceStore(appContext).deleteWorkspace(sessionId)
            }
            runCatching { SessionStore(appContext).deleteSession(sessionId) }
        }
    }

    private fun onSessionsChanged(intent: Intent) {
        val json = intent.getStringExtra(EXTRA_SESSIONS_JSON) ?: return
        try {
            val array = JSONArray(json)
            val incoming = mutableListOf<UiSession>()
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val id = obj.optString("id")
                if (id.isBlank() || id in deletedSessionIds) continue
                incoming.add(
                    UiSession(
                        id = id,
                        title = obj.optString("title")
                            .ifBlank { DEFAULT_SESSION_TITLE },
                        updatedAt = obj.optLong(
                            "updated_at", System.currentTimeMillis(),
                        ),
                    )
                )
            }
            if (incoming.isEmpty() && array.length() > 0) return
            // Store list is authoritative for store-known chats: a
            // chat deleted elsewhere disappears here too. Only
            // UI-only empty chats (never in the store) survive.
            val incomingIds = incoming.map { it.id }.toSet()
            uiOnlySessionIds.removeAll(incomingIds)
            val uiOnly = sessions.filter {
                (it.id in uiOnlySessionIds ||
                    it.id == currentSessionId) && it.id !in incomingIds
            }
            val merged = (incoming + uiOnly)
                .sortedByDescending { it.updatedAt }
            if (merged.isEmpty()) return
            sessions.clear()
            sessions.addAll(merged)
            saveSessions()
            persistSessionSets()
            refreshDrawerEmpty()
            refreshStoredSessionsAsync()
            if (sessions.none { it.id == currentSessionId }) {
                selectSession(sessions.first().id, closeDrawer = false)
            }
        } catch (_: Exception) {
            // ভুল JSON এলে আগের তালিকাই থাকে।
        }
    }

    // ------------------------------------------------------------------ ট্যাব

    private fun setupTabs() {
        val titles = listOf(
            getString(R.string.nav_chat),
            getString(R.string.nav_preview),
            getString(R.string.nav_artifacts),
            getString(R.string.nav_browser),
            "কী",
            "কানেক্টর",
        )
        titles.forEach { title -> tabLayout.addTab(tabLayout.newTab().setText(title)) }
        tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) = showTab(tab.position)
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            // Reselecting the open tab refreshes it (preview/files
            // re-read from disk via hostTabFragment).
            override fun onTabReselected(tab: TabLayout.Tab) = showTab(tab.position)
        })
        // Restored tab (recreation) or last-open tab (fresh launch),
        // set in onCreate before setupTabs.
        tabLayout.getTabAt(currentTab)?.select()
        showTab(currentTab)
    }

    private fun showTab(position: Int) {
        val previousTab = currentTab
        currentTab = position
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
        val chatOnly = if (position == TAB_CHAT) View.VISIBLE else View.GONE
        findViewById<View>(R.id.modeScroll).visibility = chatOnly
        findViewById<View>(R.id.composerRow).visibility = chatOnly
        // Attachment chips belong to the composer: chat tab only, and
        // only while something is actually attached (picker decides).
        attachmentPicker?.setChatVisible(position == TAB_CHAT)
        hostTabFragment(position)
        // A hidden preview must not keep running generated JS.
        previewFragment?.setPreviewVisible(position == TAB_PREVIEW)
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
                    browserFragment?.controller
                        ?.let { registerBrowserController(it) }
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
                previewFragment = fragment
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
                val fragment = BrowserFragment.newInstance(uid = browserUid)
                browserFragment = fragment
                supportFragmentManager.beginTransaction()
                    .replace(R.id.containerBrowser, fragment)
                    .commitNowAllowingStateLoss()
                findViewById<View>(R.id.tvBrowserPlaceholder).visibility =
                    View.GONE
                observeBrowserController(fragment)
                fragment.controller?.let { registerBrowserController(it) }
                true
            }
            TAB_KEYS -> hostReflective(
                containerId = R.id.containerKeys,
                placeholderId = R.id.tvKeysPlaceholder,
                candidates = listOf(
                    "com.farid.websitebuilder.keys.KeysFragment",
                    "com.farid.websitebuilder.ui.KeysFragment",
                ),
            )
            TAB_CONNECTORS -> hostReflective(
                containerId = R.id.containerConnectors,
                placeholderId = R.id.tvConnectorsPlaceholder,
                candidates = listOf(
                    "com.farid.websitebuilder.ui.ConnectorsFragment",
                    "com.farid.websitebuilder.connectors.ConnectorsFragment",
                ),
            )
            else -> false
        }
        if (hosted) hostedTabs.add(position)
    }

    private fun registerBrowserController(
        controller: com.farid.websitebuilder.browser.BrowserController,
    ) {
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
                fragment.controller?.let { registerBrowserController(it) }
            } else {
                registeredBrowserController?.let {
                    Wiring.unregisterBrowser(it)
                }
                registeredBrowserController = null
            }
        }
    }

    /** Account changed: clear the runtime cookie jar and re-host the
     *  browser fragment under the new uid's vault. */
    private fun rehostBrowserIfUidChanged() {
        val uid = currentUid()
        if (uid == browserUid && browserFragment != null) return
        val oldUid = browserUid
        browserUid = uid
        runCatching { CookieVault(this, oldUid).clearRuntimeJar() }
        if (browserFragment == null) return
        registeredBrowserController?.let { Wiring.unregisterBrowser(it) }
        registeredBrowserController = null
        val fragment = BrowserFragment.newInstance(uid = uid)
        browserFragment = fragment
        hostedTabs.add(TAB_BROWSER)
        supportFragmentManager.beginTransaction()
            .replace(R.id.containerBrowser, fragment)
            .commitNowAllowingStateLoss()
        observeBrowserController(fragment)
        fragment.controller?.let { registerBrowserController(it) }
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
                is PreviewFragment -> previewFragment = fragment
                is BrowserFragment -> {
                    browserFragment = fragment
                    browserUid = fragment.arguments
                        ?.getString(BrowserFragment.ARG_UID)
                        ?.takeIf { it.isNotBlank() } ?: "local"
                    findViewById<View>(R.id.tvBrowserPlaceholder).visibility =
                        View.GONE
                    observeBrowserController(fragment)
                }
            }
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
                        currentTab == TAB_BROWSER &&
                            browserFragment?.handleBackPressed() == true -> Unit
                        currentTab != TAB_CHAT ->
                            tabLayout.getTabAt(TAB_CHAT)?.select()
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
        currentMode = modeBySession[sessionId]
            ?: prefs.getString(KEY_MODE, MODE_CODER) ?: MODE_CODER
        syncAgentModePref()
        paintModes?.invoke()
    }

    private fun setupModes() {
        currentMode = modeBySession[currentSessionId]
            ?: prefs.getString(KEY_MODE, null)
            ?: when (Prefs.get(this).agentMode) {
                AgentMode.GENERAL -> MODE_GENERAL
                AgentMode.IMAGE -> MODE_IMAGE
                AgentMode.SEARCH -> MODE_SEARCH
                AgentMode.CODER -> MODE_CODER
            }
        syncAgentModePref()
        val buttons = listOf(
            findViewById<Button>(R.id.btnModeCoder),
            findViewById<Button>(R.id.btnModeGeneral),
            findViewById<Button>(R.id.btnModeImage),
            findViewById<Button>(R.id.btnModeSearch),
        )
        fun paint() {
            buttons.forEach { button ->
                val selected = button.tag == currentMode
                button.alpha = if (selected) 1f else 0.55f
                // Colour as well as alpha/bold, so the selected mode
                // is unambiguous in both light and dark palettes.
                button.setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (selected) R.color.primary
                        else R.color.text_secondary,
                    )
                )
                button.setTypeface(
                    null,
                    if (selected) android.graphics.Typeface.BOLD
                    else android.graphics.Typeface.NORMAL
                )
            }
            etComposer.hint = getString(
                when (currentMode) {
                    MODE_IMAGE -> R.string.composer_hint_image
                    MODE_SEARCH -> R.string.composer_hint_search
                    else -> R.string.composer_hint
                }
            )
        }
        buttons.forEach { button ->
            button.setOnClickListener {
                currentMode = button.tag as String
                prefs.edit().putString(KEY_MODE, currentMode).apply()
                if (currentSessionId.isNotBlank()) {
                    modeBySession[currentSessionId] = currentMode
                    persistModes()
                }
                syncAgentModePref()
                paint()
            }
        }
        paintModes = { paint() }
        paint()
    }

    private fun setupComposer() {
        // Legacy unbound draft: bind it once to the open chat, then
        // clear the slot so it can never bleed into another chat.
        val legacyDraft = Prefs.get(this).unsentDraft
        if (legacyDraft.isNotEmpty()) {
            if (currentSessionId.isNotBlank() &&
                composerDrafts[currentSessionId].isNullOrEmpty()
            ) {
                composerDrafts[currentSessionId] = legacyDraft
                persistDrafts()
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
                if (value.isEmpty()) composerDrafts.remove(sessionId)
                else composerDrafts[sessionId] = value
                draftSaveJob?.cancel()
                draftSaveJob = lifecycleScope.launch {
                    delay(400)
                    persistDrafts()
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
                // Stop only the open chat's turn, and only flip the
                // UI when the service state confirms it stopped
                // (StateFlow will not re-emit an unchanged running).
                val target = currentSessionId
                val sent = startAgentService(
                    Intent(ACTION_AGENT_STOP)
                        .putExtra(EXTRA_SESSION_ID, target)
                )
                if (!sent) {
                    toast("থামানো যায়নি — আবার চেষ্টা করুন।")
                    refreshWorkingUi()
                } else {
                    tvStatus.text = "থামানো হচ্ছে…"
                    lifecycleScope.launch {
                        delay(4_000)
                        if (!isDestroyed &&
                            AgentWorkService.state.value.running &&
                            AgentWorkService.state.value.chatId == target
                        ) {
                            toast("থামানো যায়নি — কাজ এখনো চলছে।")
                            refreshWorkingUi()
                        }
                    }
                }
            } else {
                val text = etComposer.text.toString()
                val picker = attachmentPicker
                if (picker?.isImportingCurrentChat == true) {
                    toast("একটু অপেক্ষা করুন — ফাইল তৈরি হচ্ছে।")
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
                    persistDrafts()
                    picker.prepareForSend(
                        projectRoot = currentProjectPath()?.let { File(it) },
                        onReady = { promptNote, displayNote, attachments ->
                            if (sendSessionId in deletedSessionIds) {
                                // Deleted mid-copy: surface the text
                                // in the now-open chat, lose nothing.
                                if (text.isNotBlank()) {
                                    etComposer.setText(text)
                                    etComposer.setSelection(text.length)
                                }
                                toast("চ্যাটটি মুছে গেছে — লেখাটি এখানে রাখা আছে।")
                            } else if (sendSessionId in localWorkingChatIds ||
                                runningChatId == sendSessionId
                            ) {
                                picker.restorePending(
                                    sendSessionId, attachments,
                                )
                                restoreComposerText(sendSessionId, text)
                                toast("আগের কাজটি শেষ হলে আবার পাঠান।")
                            } else {
                                sendUserText(text, promptNote, displayNote)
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
        if (sessionId == currentSessionId &&
            etComposer.text.isBlank()
        ) {
            etComposer.setText(text)
            etComposer.setSelection(text.length)
        } else if (sessionId !in deletedSessionIds) {
            composerDrafts[sessionId] = text
            persistDrafts()
        } else if (etComposer.text.isBlank()) {
            etComposer.setText(text)
            etComposer.setSelection(text.length)
        }
    }

    private var voiceSessionId: String = ""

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
            persistDrafts()
        }
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            startCall()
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
                        .setTitle("মাইক্রোফোন অনুমতি")
                        .setMessage(
                            "কলের জন্য মাইক্রোফোন অনুমতি লাগবে। " +
                                "ফোনের সেটিংস থেকে চালু করুন।"
                        )
                        .setNegativeButton(R.string.cancel, null)
                        .setPositiveButton("সেটিংস") { _, _ ->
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
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "bn-BD")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "বাংলায় বলুন…")
        }
        voiceSessionId = currentSessionId
        runCatching { voiceLauncher.launch(intent) }
            .onFailure {
                toast("এই ফোনে বলে লেখার সুবিধা পাওয়া যায়নি।")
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

    private fun startCall() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            toast(getString(R.string.mic_permission_needed))
            return
        }
        // LiveCallService session_id extra পড়ে না — ব্রিজকে সরাসরি জানাই
        // কোন চ্যাটে বলা কথা/উত্তর যাবে।
        App.activeCallSessionId = currentSessionId
        val started = startNamedService(
            LIVE_CALL_SERVICE_CLASS,
            Intent(ACTION_CALL_START).putExtra(EXTRA_SESSION_ID, currentSessionId),
        )
        if (!started) {
            // Do not paint a fake in-call panel (timer/mute/PTT) when
            // the service never started. প্যানেল লুকানো থাকে বলে
            // ব্যর্থতাটা toast-এ জানাতে হয়, নইলে আইকন ট্যাপে নীরব থাকে।
            setCallStatus("কল সার্ভিস চালু করা গেল না")
            toast("কল সার্ভিস চালু করা গেল না")
            return
        }
        callActive = true
        callMuted = false
        callStartedAtMs = System.currentTimeMillis()
        paintCallPanel()
        setCallStatus(getString(R.string.call_connecting))
        timerHandler.removeCallbacks(timerTick)
        timerHandler.post(timerTick)
    }

    private fun stopCall() {
        val sent = startNamedService(
            LIVE_CALL_SERVICE_CLASS,
            Intent(ACTION_CALL_STOP).putExtra(EXTRA_SESSION_ID, currentSessionId),
        )
        if (!sent) {
            // startNamedService's fallback stopService kills the
            // service, whose onDestroy clears its state flow; the
            // collector then flips the UI. Say so honestly meanwhile.
            toast("কল থামাতে সমস্যা হয়েছে।")
            if (!LiveCallService.state.value.inCall) {
                callActive = false
                timerHandler.removeCallbacks(timerTick)
                paintCallPanel()
                setCallStatus("কল শেষ হয়েছে")
            }
            return
        }
        // UI flips on service-state confirmation (collector), not
        // optimistically: a failed end must not paint "ended".
        setCallStatus("কল শেষ করা হচ্ছে…")
    }

    private fun paintCallPanel() {
        findViewById<Button>(R.id.btnCallMute).text =
            getString(if (callMuted) R.string.call_unmute else R.string.call_mute)
        findViewById<Button>(R.id.btnCallToggle).text =
            getString(if (callActive) R.string.call_end else R.string.call_start)
        findViewById<View>(R.id.btnCallMute).visibility =
            if (callActive) View.VISIBLE else View.GONE
        findViewById<View>(R.id.btnCallPtt).visibility =
            if (callActive) View.VISIBLE else View.GONE
        findViewById<View>(R.id.tvCallTimer).visibility =
            if (callActive) View.VISIBLE else View.GONE
        if (!callActive) {
            findViewById<TextView>(R.id.tvCallTranscript).visibility = View.GONE
        }
    }

    private fun setCallStatus(text: String) {
        findViewById<TextView>(R.id.tvCallStatus).text = text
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
                timerHandler.removeCallbacks(timerTick)
                paintCallPanel()
                setCallStatus(getString(R.string.call_failed))
                // প্যানেল লুকানো — ব্যর্থতা toast-এ না জানালে দেখাই যাবে না।
                toast(getString(R.string.call_failed))
            }
            "ended" -> {
                callActive = false
                timerHandler.removeCallbacks(timerTick)
                paintCallPanel()
                setCallStatus("কল শেষ হয়েছে")
            }
        }
        intent.getStringExtra(EXTRA_TRANSCRIPT)
            ?.takeIf { it.isNotBlank() && callActive }?.let { line ->
            val tv = findViewById<TextView>(R.id.tvCallTranscript)
            tv.text = line
            tv.visibility = View.VISIBLE
        }
    }

    private fun sendCallControl(control: String) {
        sendBroadcast(
            Intent(ACTION_CALL_CONTROL)
                .setPackage(packageName)
                .putExtra(EXTRA_CONTROL, control)
                .putExtra(EXTRA_SESSION_ID, currentSessionId)
        )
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
                    if (!state.running) {
                        // The chat that was running is done (also
                        // when the service was killed and reports a
                        // bare idle). Queued / just-sent chats stay:
                        // an idle emission right after send must not
                        // reopen the double-send window.
                        state.chatId?.let {
                            localWorkingChatIds.remove(it)
                        }
                        previousRunning?.let {
                            localWorkingChatIds.remove(it)
                        }
                    }
                    refreshWorkingUi(
                        serviceStatus = state.statusText
                            .takeIf { it.isNotBlank() },
                    )
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                LiveCallService.state.collect { state ->
                    if (state.inCall && !callActive) {
                        callActive = true
                        callStartedAtMs = state.startedAtWallMs
                            .takeIf { it > 0 }
                            ?: System.currentTimeMillis()
                        paintCallPanel()
                        timerHandler.removeCallbacks(timerTick)
                        timerHandler.post(timerTick)
                    } else if (!state.inCall && callActive) {
                        callActive = false
                        timerHandler.removeCallbacks(timerTick)
                        paintCallPanel()
                        setCallStatus("কল শেষ হয়েছে")
                    }
                    if (state.inCall && state.muted != callMuted) {
                        callMuted = state.muted
                        findViewById<Button>(R.id.btnCallMute).text =
                            getString(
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
            tabLayout.getTabAt(TAB_CONNECTORS)?.select()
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
                    toast(
                        result.fold(
                            onSuccess = { "${it.name} সংযুক্ত হয়েছে ✓" },
                            onFailure = { "সংযোগ ব্যর্থ: ${it.message}" },
                        )
                    )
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
            if (sessions.any { it.id == id }) {
                selectSession(id, closeDrawer = false)
            } else {
                // Chat created in background after onCreate: look it
                // up in the store and materialise it, never silently
                // land on the wrong chat.
                val appContext = applicationContext
                lifecycleScope.launch {
                    val stored = withContext(Dispatchers.IO) {
                        runCatching {
                            SessionStore(appContext).getSession(id)
                        }.getOrNull()
                    }
                    if (stored != null && !isDestroyed &&
                        id !in deletedSessionIds
                    ) {
                        ensureUiSession(stored)
                        selectSession(id, closeDrawer = false)
                    }
                }
            }
        }
        when (openTab) {
            "preview" -> tabLayout.getTabAt(TAB_PREVIEW)?.select()
            "files" -> tabLayout.getTabAt(TAB_FILES)?.select()
            "browser" -> tabLayout.getTabAt(TAB_BROWSER)?.select()
            "keys" -> tabLayout.getTabAt(TAB_KEYS)?.select()
            "connectors" -> tabLayout.getTabAt(TAB_CONNECTORS)?.select()
            "chat" -> tabLayout.getTabAt(TAB_CHAT)?.select()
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
        try {
            val array = JSONArray(prefs.getString(KEY_SESSIONS, "[]"))
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val id = obj.getString("id")
                if (id in deletedSessionIds) continue
                sessions.add(
                    UiSession(
                        id = id,
                        title = obj.optString("title")
                            .ifBlank { DEFAULT_SESSION_TITLE },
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
            saveSessions()
        }
        currentSessionId = prefs.getString(KEY_CURRENT_SESSION, null)
            ?.takeIf { id -> sessions.any { it.id == id } }
            ?: sessions.first().id
    }

    private fun saveSessions(commit: Boolean = false) {
        val array = JSONArray()
        sessions.forEach { session ->
            array.put(
                JSONObject()
                    .put("id", session.id)
                    .put("title", session.title)
                    .put("updated_at", session.updatedAt)
            )
        }
        val editor = prefs.edit().putString(KEY_SESSIONS, array.toString())
        // Delete path commits: apply() can lose the removal if the
        // process is killed before the async flush.
        if (commit) editor.commit() else editor.apply()
    }

    private fun messagesKey(sessionId: String) = "messages_$sessionId"

    /** Prefs-cache messages only (no SessionStore merge). Served
     *  from the in-memory cache after first read. */
    private fun loadCachedMessages(sessionId: String): MutableList<ChatItem.Message> {
        messageCache[sessionId]?.let { return it }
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
                    )
                )
            }
        } catch (_: Exception) {
            // নষ্ট ক্যাশ হলে খালি চ্যাট — ক্র্যাশ নয়।
        }
        messageCache[sessionId] = result
        return result
    }

    /**
     * Merge, never size-heuristic: SessionStore is the base (capped
     * at the newest 200), prefs-cache copies enrich matching store
     * messages with the options / training-lane chip the store does
     * not carry, and cache-only messages (UI error bubbles, chip-only
     * replies) are kept in timestamp order. Runs on IO.
     */
    private fun loadMessages(
        context: Context,
        sessionId: String,
    ): List<ChatItem> {
        val cached = loadCachedMessages(sessionId).toList()
        val stored = runCatching {
            SessionStore(context).messages(sessionId, MAX_CACHED_MESSAGES)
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
                    )
                }
        }.getOrDefault(emptyList())
        if (stored.isEmpty()) return cached
        val unmatched = cached.toMutableList()
        val merged = stored.map { message ->
            val matchIndex = unmatched.indexOfFirst {
                it.role == message.role && it.text == message.text
            }
            if (matchIndex < 0) {
                message
            } else {
                val match = unmatched.removeAt(matchIndex)
                message.copy(
                    options = match.options,
                    trainsOnPrompts = match.trainsOnPrompts,
                )
            }
        }
        // Cache-only leftovers (blank chip bubbles included) join in
        // timestamp order; duplicates already matched above are gone.
        return (merged + unmatched)
            .sortedBy { it.timestampMs }
            .takeLast(MAX_CACHED_MESSAGES)
    }

    private fun persistMessage(item: ChatItem.Message) {
        val sessionId = currentSessionId
        if (sessionId.isBlank() || sessionId in deletedSessionIds) return
        val existing = loadCachedMessages(sessionId)
        if (existing.none { it.id == item.id }) existing.add(item)
        while (existing.size > MAX_CACHED_MESSAGES) existing.removeAt(0)
        // Write through debounced on IO: re-serialising up to 200
        // messages on the main thread per append is ANR bait.
        cacheSaveJob?.cancel()
        cacheSaveJob = lifecycleScope.launch {
            delay(300)
            val snapshot = existing.toList()
            withContext(Dispatchers.IO) {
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
                    )
                }
                prefs.edit()
                    .putString(messagesKey(sessionId), array.toString())
                    .apply()
            }
        }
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
        const val ACTION_CALL_TOGGLE_MUTE = "com.farid.websitebuilder.bg.CALL_TOGGLE_MUTE"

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
        const val EXTRA_STATUS = "status"
        const val EXTRA_STEP_ID = "step_id"
        const val EXTRA_OPTIONS = "options"
        // Boolean: turn ran on a free lane that may train on prompts —
        // the bubble shows the honest label chip.
        const val EXTRA_TRAINS_ON_PROMPTS = "trains_on_prompts"
        const val EXTRA_SESSIONS_JSON = "sessions_json"
        const val EXTRA_STATE = "state"
        const val EXTRA_TRANSCRIPT = "transcript"
        const val EXTRA_CONTROL = "control"
        const val EXTRA_OPEN_TAB = "open_tab"
        const val EXTRA_OPEN_CALL = "open_call"

        private const val PREFS = "ui_main"
        private const val THEME_PREFS = "ui_theme"
        private const val KEY_THEME_MODE = "night_mode"
        private const val KEY_SESSIONS = "sessions"
        private const val KEY_CURRENT_SESSION = "current_session"
        private const val KEY_MODE = "mode"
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
        private const val DEFAULT_SESSION_TITLE = "নতুন চ্যাট"
        private const val MAX_CACHED_MESSAGES = 200

        /** Process scope for work activity death must not cancel:
         *  sign-in/out, connector OAuth, chat delete, restore. */
        private val appScope =
            CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** One-time startup services already ran in this process. */
        @Volatile
        private var startupServicesDone = false
    }
}
