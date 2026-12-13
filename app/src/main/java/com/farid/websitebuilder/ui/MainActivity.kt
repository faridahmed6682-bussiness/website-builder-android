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
import android.view.MotionEvent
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
import androidx.lifecycle.lifecycleScope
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
import com.farid.websitebuilder.net.RenderWake
import com.farid.websitebuilder.net.RenderWakeState
import com.farid.websitebuilder.browser.BrowserFragment
import com.farid.websitebuilder.chat.ProjectFiles
import com.farid.websitebuilder.chat.SessionStore
import com.farid.websitebuilder.connectors.ConnectorConfig
import com.farid.websitebuilder.connectors.ConnectorOAuth
import com.farid.websitebuilder.connectors.ConnectorStore
import com.farid.websitebuilder.core.App
import com.farid.websitebuilder.core.MessageRole
import com.farid.websitebuilder.core.Prefs
import com.farid.websitebuilder.core.Session
import com.farid.websitebuilder.core.Wiring
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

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

    /** Unsent composer text per chat session (in-memory; the open
     *  chat's draft also persists via Prefs.unsentDraft in onPause). */
    private val composerDrafts = mutableMapOf<String, String>()

    private lateinit var chatAdapter: ChatAdapter
    private lateinit var sessionAdapter: SessionAdapter

    /** Composer "+" ছবি/ফাইল সংযুক্তি (setupComposer-এ তৈরি)। */
    private var attachmentPicker: AttachmentPicker? = null

    /** Night-mode mask at creation/last config change (theme flip). */
    private var lastNightMode: Int = Configuration.UI_MODE_NIGHT_UNDEFINED

    private val sessions = mutableListOf<UiSession>()
    private var currentSessionId: String = ""
    private var currentMode: String = MODE_CODER
    private var agentWorking = false

    // লাইভ কল অবস্থা। কল UI: উপরের বারে শুধু 📞 আইকন (btnCallTop);
    // ট্যাপে ফুল-স্ক্রিন CallPanel খোলে, বড় পিন-প্যানেল ডিফল্টে লুকানো।
    private var callPanel: CallPanel? = null
    private var callActive = false
    private var callMuted = false
    private var callStartedAtMs = 0L
    private val timerHandler = Handler(Looper.getMainLooper())
    private val timerTick = object : Runnable {
        override fun run() {
            if (!callActive) return
            val sec = ((System.currentTimeMillis() - callStartedAtMs) / 1000).coerceAtLeast(0)
            findViewById<TextView>(R.id.tvCallTimer).text =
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
        super.onCreate(savedInstanceState)
        applySavedTheme()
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

        loadSessions()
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
        restoreHostedFragments()
        // Browser tab hosted eagerly (page stays hidden): the agent's
        // browse_* tools drive its WebView through Wiring, so the
        // controller must exist before the first turn, not only after
        // the user happens to open the tab.
        hostTabFragment(TAB_BROWSER)
        // OAuth deep link only on a fresh launch: on recreation the same
        // intent returns, but its code/state are already consumed.
        handleLaunchIntent(intent, freshLaunch = savedInstanceState == null)
        selectSession(currentSessionId, closeDrawer = false)
    }

    private fun setupStartupServices() {
        // Wake Render in background; chat usable immediately.
        RenderWake.start()
        val wakeChip = TextView(this).apply {
            visibility = View.GONE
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
        lifecycleScope.launch {
            RenderWake.state.collect { state ->
                val text = state.chipTextBn
                wakeChip.text = text ?: ""
                wakeChip.visibility = if (text == null) View.GONE else View.VISIBLE
                if (state is RenderWakeState.Ready) {
                    delay(3_000)
                    if (RenderWake.state.value == state) wakeChip.visibility = View.GONE
                }
            }
        }
        PushTokenRegistrar.registerCurrentToken(this)
        runCatching { com.farid.websitebuilder.health.HealthStore(this).load() }
        HealthScheduler.schedule(this)
        NotificationPermission.maybeRequestOnce(this, notificationPermissionLauncher)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent, freshLaunch = true)
    }

    override fun onResume() {
        super.onResume()
        // Avatar/name may have changed elsewhere (panel, settings).
        if (::avatarHeader.isInitialized) refreshAvatars()
        sideMenu?.refresh()
        // Returning from system app settings (permissions tab) or the
        // photo picker: re-read panel state instead of showing stale
        // permission/identity rows.
        if (workingPanel?.isShowing == true) workingPanel?.refresh()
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
        if (lastNightMode != Configuration.UI_MODE_NIGHT_UNDEFINED &&
            lastNightMode != newNight
        ) {
            recreate()
        }
        lastNightMode = newNight
    }

    override fun onPause() {
        // Unsent composer text survives process death (Prefs.unsentDraft
        // existed for this but was never wired up).
        if (::etComposer.isInitialized) {
            Prefs.get(this).unsentDraft = etComposer.text.toString()
            stashComposerDraft()
        }
        super.onPause()
    }

    override fun onDestroy() {
        browserFragment?.controller?.let { Wiring.unregisterBrowser(it) }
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
        chatAdapter = ChatAdapter(onOption = { option -> sendUserText(option) })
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

    private fun appendItem(item: ChatItem, persist: Boolean = true) {
        chatAdapter.add(item)
        refreshEmptyState()
        rvChat.scrollToPosition(chatAdapter.itemCount - 1)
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
        if (agentWorking) {
            // Option buttons bypass the composer's Stop state; a second
            // same-session send would overwrite the queued turn's stash
            // in App.pendingTurns and lose a message.
            toast("আগের কাজটি শেষ হলে আবার পাঠান।")
            return
        }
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
            sessionAdapter.notifyDataSetChanged()
            tvTitle.text = session.title
        }
        setAgentWorking(true)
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
            setAgentWorking(false)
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
        if (!sessionId.isNullOrBlank() && sessionId != currentSessionId) {
            // অন্য সেশনের ঘটনা: শুধু অবস্থা জানাই, বর্তমান চ্যাটে ঢোকাই না।
            tvStatus.text = when (intent.getStringExtra(EXTRA_TYPE)) {
                "done" -> getString(R.string.agent_done)
                "error" -> ""
                else -> "অন্য চ্যাটে কাজ চলছে"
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
                rvChat.scrollToPosition(chatAdapter.itemCount - 1)
            }
            "error" -> {
                setAgentWorking(false)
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
                setAgentWorking(false)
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
                // অজানা type হলেও লেখা থাকলে দেখাই — কিছু হারায় না।
                intent.getStringExtra(EXTRA_TEXT)?.takeIf { it.isNotBlank() }?.let { text ->
                    appendItem(
                        ChatItem.Message(
                            id = UUID.randomUUID().toString(),
                            role = ChatItem.Role.SYSTEM,
                            text = text,
                        )
                    )
                }
            }
        }
    }

    private fun setAgentWorking(working: Boolean) {
        agentWorking = working
        if (::avatarHeader.isInitialized) avatarHeader.isWorking = working
        btnSend.text = if (working) getString(R.string.stop) else getString(R.string.send)
        tvStatus.text = if (working) getString(R.string.agent_working) else ""
    }

    // ------------------------------------------------------------------ ড্রয়ার / সেশন

    private fun setupDrawer() {
        findViewById<Button>(R.id.btnMenu).setOnClickListener {
            sideMenu?.refresh()
            drawer.openDrawer(Gravity.START)
        }
        findViewById<Button>(R.id.btnNewChat).setOnClickListener { newSession() }
        sessionAdapter = SessionAdapter(
            onClick = { session -> selectSession(session.id, closeDrawer = true) },
            onLongClick = { session -> confirmDeleteSession(session) },
        )
        val rvSessions = findViewById<RecyclerView>(R.id.rvSessions)
        rvSessions.layoutManager = LinearLayoutManager(this)
        rvSessions.adapter = sessionAdapter
        refreshDrawerEmpty()
        // Rich side menu replaces the panel's old children (btnNewChat /
        // rvSessions / tvDrawerEmpty are gone after this; the lookups
        // above must stay before it). WhatsApp hook stays null: no
        // integration exists yet, so the row explains that honestly.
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
                val stored = runCatching {
                    SessionStore(this).listSessions()
                }.getOrDefault(emptyList())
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
            "থিম (লাইট / ডার্ক)",
            "অ্যাপ সেটিংস (ফোনের)",
        )
        AlertDialog.Builder(this)
            .setTitle("সেটিংস")
            .setItems(entries) { _, which ->
                when (which) {
                    0 -> tabLayout.getTabAt(TAB_KEYS)?.select()
                    1 -> tabLayout.getTabAt(TAB_CONNECTORS)?.select()
                    2 -> avatarPicker.showDialog()
                    3 -> showWorkingPanel(WorkingTab.IDENTITY)
                    4 -> showWorkingPanel(WorkingTab.PERMISSIONS)
                    5 -> showThemeDialog()
                    6 -> runCatching {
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
            .show()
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
        AlertDialog.Builder(this)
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
            .show()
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
        workingPanel = WorkingPanel.show(
            this,
            WorkingPanelHooks(
                onEditAvatarClick = { avatarPicker.showDialog() },
                onIdentityChanged = { refreshAvatars() },
                sessionsProvider = {
                    // Same merge as the side menu, so UI-only empty
                    // chats also appear in the panel's History tab.
                    val stored = runCatching {
                        SessionStore(this).listSessions()
                    }.getOrDefault(emptyList())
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
                onSessionClick = { sessionId ->
                    val stored = runCatching {
                        SessionStore(this).getSession(sessionId)
                    }.getOrNull()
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

    /** Account-picker result: Firebase session, then site pairing. */
    private fun onSignInResult(data: Intent?) {
        val auth = WorkingPanel.auth(this)
        lifecycleScope.launch {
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
                    toast(
                        if (paired) "সাইন ইন হয়েছে ✓"
                        else "সাইন ইন হয়েছে — সাইটের সঙ্গে যুক্ত করা যায়নি, " +
                            "ইন্টারনেট দেখে আবার চেষ্টা করুন।"
                    )
                    workingPanel?.refresh()
                    sideMenu?.refresh()
                },
                onFailure = { error ->
                    // Backing out of the picker is not an error to shout.
                    if (error.message != "Sign-in was cancelled.") {
                        toast("সাইন ইন ব্যর্থ: ${error.message}")
                    }
                    workingPanel?.refresh()
                },
            )
        }
    }

    /** Identity-tab sign-out: Firebase + site pairing + saved account. */
    private fun startSignOut() {
        lifecycleScope.launch {
            WorkingPanel.auth(this@MainActivity).signOut()
            runCatching { SiteClient(this@MainActivity).clearPairing() }
            Prefs.get(this@MainActivity).clearAccount()
            toast("সাইন আউট হয়েছে।")
            workingPanel?.refresh()
            sideMenu?.refresh()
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
    }

    private fun newSession(space: SideMenuSpace? = null) {
        // Inside a space the session must exist in SessionStore with
        // projectId = space id, or the side-menu space filter/count
        // can never see it. Plain new chat keeps the old UI-only flow.
        val storedId = space?.let {
            runCatching {
                SessionStore(this).createSession(
                    title = DEFAULT_SESSION_TITLE,
                    projectId = it.id,
                ).id
            }.getOrNull()
        }
        val session = UiSession(
            id = storedId ?: UUID.randomUUID().toString(),
            title = DEFAULT_SESSION_TITLE,
            updatedAt = System.currentTimeMillis(),
        )
        sessions.add(0, session)
        saveSessions()
        sessionAdapter.notifyDataSetChanged()
        refreshDrawerEmpty()
        selectSession(session.id, closeDrawer = true)
        tabLayout.getTabAt(TAB_CHAT)?.select()
    }

    private fun selectSession(sessionId: String, closeDrawer: Boolean) {
        val session = sessions.firstOrNull { it.id == sessionId } ?: sessions.firstOrNull()
        if (session == null) {
            newSession()
            return
        }
        if (session.id != currentSessionId) {
            // Per-chat composer: stash the outgoing chat's unsent text,
            // restore the incoming chat's (or clear). Same-session
            // reselection must not clobber what is being typed.
            stashComposerDraft()
            currentSessionId = session.id
            if (::etComposer.isInitialized) {
                val draft = composerDrafts[session.id].orEmpty()
                etComposer.setText(draft)
                etComposer.setSelection(etComposer.text.length)
            }
        }
        // Per-chat attachments: chips stash/restore with the chat,
        // like the composer draft above. Unconditional (idempotent)
        // so the first bind and same-chat reselection are covered too.
        attachmentPicker?.switchChat(session.id)
        // Per-chat preview/files: both tabs must show THIS chat's
        // project (the folder the agent writes via ProjectFiles),
        // never the default/first project or the previous chat's.
        val projectPath = currentProjectPath()
        previewFragment?.setProjectDir(projectPath)
        filesFragment()?.setProjectDir(projectPath)
        prefs.edit().putString(KEY_CURRENT_SESSION, currentSessionId).apply()
        // core/App-এর লাইভ-কল ব্রিজ এই session-এই উত্তর জমা রাখে।
        Prefs.get(this).activeSessionId = currentSessionId
        tvTitle.text = session.title
        chatAdapter.submit(loadMessages(session.id))
        refreshEmptyState()
        if (chatAdapter.itemCount > 0) rvChat.scrollToPosition(chatAdapter.itemCount - 1)
        sessionAdapter.notifyDataSetChanged()
        if (closeDrawer) drawer.closeDrawer(Gravity.START)
    }

    private fun confirmDeleteSession(session: UiSession) {
        AlertDialog.Builder(this)
            .setTitle("চ্যাট মুছবেন?")
            .setMessage("“${session.title}” চ্যাটটি মুছে যাবে।")
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                deleteSession(session.id)
            }
            .show()
    }

    /**
     * Delete a chat everywhere (SessionStore + UI cache). Returns true
     * when the chat existed. Shared by the old drawer long-press and
     * the side menu's onDeleteChat (which confirms before calling).
     */
    private fun deleteSession(sessionId: String): Boolean {
        // SessionStore is merged back into the drawer on load /
        // sessions-changed, so deleting only the UI cache would
        // resurrect the chat.
        val existed = sessions.any { it.id == sessionId } ||
            runCatching {
                SessionStore(this).getSession(sessionId) != null
            }.getOrDefault(false)
        runCatching { SessionStore(this).deleteSession(sessionId) }
        sessions.removeAll { it.id == sessionId }
        composerDrafts.remove(sessionId)
        attachmentPicker?.discardChat(sessionId)
        prefs.edit().remove(messagesKey(sessionId)).apply()
        saveSessions()
        sessionAdapter.notifyDataSetChanged()
        refreshDrawerEmpty()
        if (currentSessionId == sessionId) {
            if (sessions.isEmpty()) newSession()
            else selectSession(sessions.first().id, closeDrawer = false)
        }
        return existed
    }

    private fun onSessionsChanged(intent: Intent) {
        val json = intent.getStringExtra(EXTRA_SESSIONS_JSON) ?: return
        try {
            val array = JSONArray(json)
            val incoming = mutableListOf<UiSession>()
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val id = obj.optString("id")
                if (id.isBlank()) continue
                incoming.add(
                    UiSession(
                        id = id,
                        title = obj.optString("title").ifBlank { DEFAULT_SESSION_TITLE },
                        updatedAt = obj.optLong("updated_at", System.currentTimeMillis()),
                    )
                )
            }
            if (incoming.isEmpty()) return
            // Merge, replace নয়: SessionStore-এ শুধু যেসব চ্যাটে turn
            // চলেছে সেগুলো থাকে; UI-তে তৈরি খালি চ্যাট হারানো যাবে না।
            val merged = (incoming + sessions)
                .distinctBy { it.id }
                .sortedByDescending { it.updatedAt }
            sessions.clear()
            sessions.addAll(merged)
            saveSessions()
            sessionAdapter.notifyDataSetChanged()
            refreshDrawerEmpty()
            if (sessions.none { it.id == currentSessionId }) {
                selectSession(sessions.first().id, closeDrawer = false)
            }
        } catch (_: Exception) {
            // ভুল JSON এলে আগের তালিকাই থাকে।
        }
    }

    private inner class SessionAdapter(
        private val onClick: (UiSession) -> Unit,
        private val onLongClick: (UiSession) -> Unit,
    ) : RecyclerView.Adapter<SessionAdapter.Holder>() {

        inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(android.R.id.text1)
            val subtitle: TextView = view.findViewById(android.R.id.text2)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = layoutInflater.inflate(
                android.R.layout.simple_list_item_2, parent, false
            )
            view.setPadding(dp(10), dp(10), dp(10), dp(10))
            return Holder(view)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val session = sessions[position]
            val selected = session.id == currentSessionId
            holder.title.text = session.title
            holder.title.textSize = 14f
            holder.title.maxLines = 1
            holder.title.ellipsize = android.text.TextUtils.TruncateAt.END
            holder.title.setTextColor(
                ContextCompat.getColor(
                    this@MainActivity,
                    if (selected) R.color.primary else R.color.text_primary
                )
            )
            holder.subtitle.text = if (selected) "এখন খোলা আছে" else "চ্যাট"
            holder.subtitle.textSize = 11f
            holder.subtitle.setTextColor(
                ContextCompat.getColor(this@MainActivity, R.color.text_secondary)
            )
            holder.itemView.setBackgroundColor(
                ContextCompat.getColor(
                    this@MainActivity,
                    if (selected) R.color.surface_container else R.color.transparent
                )
            )
            holder.itemView.setOnClickListener { onClick(session) }
            holder.itemView.setOnLongClickListener {
                onLongClick(session)
                true
            }
        }

        override fun getItemCount(): Int = sessions.size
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
        showTab(TAB_CHAT)
    }

    private fun showTab(position: Int) {
        currentTab = position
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
    private fun currentProjectPath(): String? {
        if (currentSessionId.isBlank()) return null
        return runCatching {
            ProjectFiles.forProject(this, currentSessionId).root.absolutePath
        }.getOrNull()
    }

    private fun filesFragment(): FilesFragment? =
        supportFragmentManager.findFragmentById(R.id.containerFiles)
            as? FilesFragment

    /** ট্যাবের ফ্র্যাগমেন্ট প্রথমবার খোলার সময় বসে (lazy)। */
    private fun hostTabFragment(position: Int) {
        if (position == TAB_CHAT || position in hostedTabs) {
            if (position == TAB_PREVIEW) previewFragment?.refresh()
            if (position == TAB_FILES) refreshFilesFragment()
            return
        }
        hostedTabs.add(position)
        when (position) {
            TAB_PREVIEW -> {
                val fragment = PreviewFragment.newInstance(currentProjectPath())
                previewFragment = fragment
                supportFragmentManager.beginTransaction()
                    .replace(R.id.containerPreview, fragment)
                    .commitNowAllowingStateLoss()
            }
            TAB_FILES -> {
                // Direct (not reflective): it needs this chat's project
                // path, which a no-arg reflective instance cannot get —
                // it fell back to the first project folder instead.
                val fragment = FilesFragment.newInstance(currentProjectPath())
                supportFragmentManager.beginTransaction()
                    .replace(R.id.containerFiles, fragment)
                    .commitNowAllowingStateLoss()
                findViewById<View>(R.id.tvFilesPlaceholder).visibility =
                    View.GONE
            }
            TAB_BROWSER -> {
                // Direct (not reflective): Wiring needs the fragment's
                // BrowserController for the agent's browse_* tools.
                val fragment = BrowserFragment.newInstance(uid = "local")
                browserFragment = fragment
                supportFragmentManager.beginTransaction()
                    .replace(R.id.containerBrowser, fragment)
                    .commitNowAllowingStateLoss()
                findViewById<View>(R.id.tvBrowserPlaceholder).visibility =
                    View.GONE
                fragment.controller?.let { Wiring.registerBrowser(it) }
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
                is PreviewFragment -> previewFragment = fragment
                is BrowserFragment -> {
                    browserFragment = fragment
                    findViewById<View>(R.id.tvBrowserPlaceholder).visibility =
                        View.GONE
                    // Its view (and controller) may not exist yet during
                    // onCreate; register once the container is laid out.
                    findViewById<View>(containerId).post {
                        fragment.controller?.let { Wiring.registerBrowser(it) }
                    }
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

    private fun hostReflective(containerId: Int, placeholderId: Int, candidates: List<String>) {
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
                    return
                }
            } catch (_: Exception) {
                // এই নামে ফ্র্যাগমেন্ট নেই — পরেরটা দেখি, শেষে প্লেসহোল্ডার থাকে।
            }
        }
    }

    // ------------------------------------------------------------------ মোড + কম্পোজার

    private fun setupModes() {
        currentMode = prefs.getString(KEY_MODE, MODE_CODER) ?: MODE_CODER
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
                paint()
            }
        }
        paint()
    }

    private fun setupComposer() {
        val draft = Prefs.get(this).unsentDraft
        if (draft.isNotEmpty() && etComposer.text.isEmpty()) {
            etComposer.setText(draft)
            etComposer.setSelection(etComposer.text.length)
        }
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
                startAgentService(
                    Intent(ACTION_AGENT_STOP).putExtra(EXTRA_SESSION_ID, currentSessionId)
                )
                setAgentWorking(false)
                tvStatus.text = "থামানো হয়েছে"
            } else {
                val text = etComposer.text.toString()
                val picker = attachmentPicker
                if (picker?.isImportingCurrentChat == true) {
                    // A pick is still landing; sending now would split
                    // the file into the next turn by accident.
                    toast("একটু অপেক্ষা করুন — ফাইল তৈরি হচ্ছে।")
                } else if (picker == null || !picker.hasPending) {
                    if (text.isBlank()) return@setOnClickListener
                    etComposer.text.clear()
                    sendUserText(text)
                } else {
                    // Copy attachments into this chat's project folder
                    // first (async); composer text/chips are only
                    // cleared once the copy succeeds, so a failure
                    // loses nothing and the user can retry. The picker
                    // rolls the copy back itself if the chat is switched
                    // mid-copy, so onReady always belongs to this chat.
                    val sendSessionId = currentSessionId
                    picker.prepareForSend(
                        projectRoot = currentProjectPath()?.let { File(it) },
                        onReady = { promptNote, displayNote, attachments ->
                            if (agentWorking) {
                                // Another turn started during the copy
                                // and sendUserText would refuse: give
                                // the chips back, keep the text, lose
                                // nothing.
                                picker.restorePending(sendSessionId, attachments)
                                toast("আগের কাজটি শেষ হলে আবার পাঠান।")
                            } else {
                                // Clear only what was sent; text typed
                                // or dictated during the copy stays.
                                val now = etComposer.text.toString()
                                when {
                                    now == text -> etComposer.text.clear()
                                    text.isNotEmpty() && now.startsWith(text) -> {
                                        val rest = now.removePrefix(text).trimStart()
                                        etComposer.setText(rest)
                                        etComposer.setSelection(rest.length)
                                    }
                                }
                                sendUserText(text, promptNote, displayNote)
                            }
                        },
                        onError = { toast(it) },
                    )
                }
            }
        }
        findViewById<Button>(R.id.btnMic).setOnClickListener { startVoiceInput() }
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
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_VOICE)
        } catch (_: Exception) {
            toast("এই ফোনে বলে লেখার সুবিধা পাওয়া যায়নি।")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_VOICE && resultCode == Activity.RESULT_OK) {
            val spoken = data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                .orEmpty()
            if (spoken.isNotBlank()) {
                val existing = etComposer.text.toString().trim()
                etComposer.setText(if (existing.isEmpty()) spoken else "$existing $spoken")
                etComposer.setSelection(etComposer.text.length)
            }
        }
    }

    // ------------------------------------------------------------------ লাইভ কল প্যানেল

    private fun setupLiveCallPanel() {
        findViewById<Button>(R.id.btnCallToggle).setOnClickListener {
            if (callActive) stopCall() else startCall()
        }
        findViewById<Button>(R.id.btnCallMute).setOnClickListener {
            callMuted = !callMuted
            findViewById<Button>(R.id.btnCallMute).text =
                getString(if (callMuted) R.string.call_unmute else R.string.call_mute)
            // LiveCallService-এর আসল mute action (toggle)।
            startNamedService(LIVE_CALL_SERVICE_CLASS, Intent(ACTION_CALL_TOGGLE_MUTE))
        }
        val ptt = findViewById<Button>(R.id.btnCallPtt)
        ptt.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    setCallStatus(getString(R.string.ptt_listening))
                    sendCallControl("ptt_down")
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    setCallStatus(getString(R.string.call_listening))
                    sendCallControl("ptt_up")
                    true
                }
                else -> false
            }
        }
    }

    private fun startCall() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC
            )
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
        startNamedService(
            LIVE_CALL_SERVICE_CLASS,
            Intent(ACTION_CALL_STOP).putExtra(EXTRA_SESSION_ID, currentSessionId),
        )
        callActive = false
        timerHandler.removeCallbacks(timerTick)
        paintCallPanel()
        setCallStatus("কল শেষ হয়েছে")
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
        intent.getStringExtra(EXTRA_TRANSCRIPT)?.takeIf { it.isNotBlank() }?.let { line ->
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

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_MIC) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                startCall()
            } else {
                toast(getString(R.string.mic_permission_denied))
            }
        }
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
            AgentWorkService.state.collect { state ->
                if (state.running) {
                    if (!agentWorking) setAgentWorking(true)
                    if (state.statusText.isNotBlank()) tvStatus.text = state.statusText
                } else if (agentWorking) {
                    agentWorking = false
                    btnSend.text = getString(R.string.send)
                }
            }
        }
        lifecycleScope.launch {
            LiveCallService.state.collect { state ->
                if (state.inCall && !callActive) {
                    callActive = true
                    callStartedAtMs = state.startedAtWallMs
                        .takeIf { it > 0 } ?: System.currentTimeMillis()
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
                        getString(if (callMuted) R.string.call_unmute else R.string.call_mute)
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
            lifecycleScope.launch {
                val result = ConnectorOAuth.handleCallback(
                    this@MainActivity,
                    ConnectorStore(this@MainActivity),
                    ConnectorConfig(this@MainActivity),
                    data,
                )
                toast(
                    result.fold(
                        onSuccess = { "${it.name} সংযুক্ত হয়েছে ✓" },
                        onFailure = { "সংযোগ ব্যর্থ: ${it.message}" },
                    )
                )
            }
            return
        }
        // bg/Notifications-এর extras: bg_chat_id, bg_open_live_call।
        (intent.getStringExtra(EXTRA_SESSION_ID) ?: intent.getStringExtra("bg_chat_id"))
            ?.takeIf { it.isNotBlank() }?.let { id ->
            if (sessions.any { it.id == id }) selectSession(id, closeDrawer = false)
        }
        when (intent.getStringExtra(EXTRA_OPEN_TAB)) {
            "preview" -> tabLayout.getTabAt(TAB_PREVIEW)?.select()
            "files" -> tabLayout.getTabAt(TAB_FILES)?.select()
            "browser" -> tabLayout.getTabAt(TAB_BROWSER)?.select()
            "keys" -> tabLayout.getTabAt(TAB_KEYS)?.select()
            "connectors" -> tabLayout.getTabAt(TAB_CONNECTORS)?.select()
            "chat" -> tabLayout.getTabAt(TAB_CHAT)?.select()
        }
        if (intent.getBooleanExtra(EXTRA_OPEN_CALL, false) ||
            intent.getBooleanExtra("bg_open_live_call", false)
        ) {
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
                sessions.add(
                    UiSession(
                        id = obj.getString("id"),
                        title = obj.optString("title").ifBlank { DEFAULT_SESSION_TITLE },
                        updatedAt = obj.optLong("updated_at", 0L),
                    )
                )
            }
        } catch (_: Exception) {
            sessions.clear()
        }
        // SessionStore-এর চ্যাটও মেলাই (লাইভ কল/ব্যাকগ্রাউন্ড turn সেখানেই
        // জমে; prefs ক্যাশ হারালেও ড্রয়ার খালি দেখাবে না)।
        runCatching {
            val stored = SessionStore(this).listSessions().map {
                UiSession(
                    id = it.id,
                    title = it.title.ifBlank { DEFAULT_SESSION_TITLE },
                    updatedAt = it.updatedAtMs,
                )
            }
            val merged = (stored + sessions).distinctBy { it.id }
            sessions.clear()
            sessions.addAll(merged)
        }
        sessions.sortByDescending { it.updatedAt }
        if (sessions.isEmpty()) {
            sessions.add(
                UiSession(
                    id = UUID.randomUUID().toString(),
                    title = DEFAULT_SESSION_TITLE,
                    updatedAt = System.currentTimeMillis(),
                )
            )
            saveSessions()
        }
        currentSessionId = prefs.getString(KEY_CURRENT_SESSION, null)
            ?.takeIf { id -> sessions.any { it.id == id } }
            ?: sessions.first().id
    }

    private fun saveSessions() {
        val array = JSONArray()
        sessions.forEach { session ->
            array.put(
                JSONObject()
                    .put("id", session.id)
                    .put("title", session.title)
                    .put("updated_at", session.updatedAt)
            )
        }
        prefs.edit().putString(KEY_SESSIONS, array.toString()).apply()
    }

    private fun messagesKey(sessionId: String) = "messages_$sessionId"

    /** Prefs-cache messages only (no SessionStore merge). */
    private fun loadCachedMessages(sessionId: String): MutableList<ChatItem.Message> {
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
        return result
    }

    private fun loadMessages(sessionId: String): List<ChatItem> {
        val result = loadCachedMessages(sessionId)
        // ব্যাকগ্রাউন্ড/লাইভ turn-এর broadcast মিস হলে prefs ক্যাশ পিছিয়ে
        // থাকে; SessionStore-এ বেশি বার্তা থাকলে সেটাই সত্য।
        val stored = runCatching {
            SessionStore(this).messages(sessionId)
                .filter { it.content.isNotBlank() }
                .map { message ->
                    ChatItem.Message(
                        id = message.id,
                        role = when (message.role) {
                            MessageRole.USER -> ChatItem.Role.USER
                            MessageRole.ERROR -> ChatItem.Role.ERROR
                            MessageRole.SYSTEM, MessageRole.TOOL -> ChatItem.Role.SYSTEM
                            MessageRole.ASSISTANT -> ChatItem.Role.ASSISTANT
                        },
                        text = message.content,
                        timestampMs = message.createdAtMs,
                    )
                }
        }.getOrDefault(emptyList())
        return if (stored.size > result.size) stored else result
    }

    private fun persistMessage(item: ChatItem.Message) {
        // Cache-only load: loadMessages() merges SessionStore, which
        // already contains this message by broadcast time, so appending
        // to the merged list duplicated it in the cache (and the larger
        // cache then won the next load, showing it twice).
        val existing = loadCachedMessages(currentSessionId)
        if (existing.none { it.id == item.id }) existing.add(item)
        val trimmed = existing.takeLast(MAX_CACHED_MESSAGES)
        val array = JSONArray()
        trimmed.forEach { message ->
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
        prefs.edit().putString(messagesKey(currentSessionId), array.toString()).apply()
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
        private const val DEFAULT_SESSION_TITLE = "নতুন চ্যাট"
        private const val MAX_CACHED_MESSAGES = 200
        private const val REQUEST_VOICE = 4101
        private const val REQUEST_MIC = 4102
    }
}
