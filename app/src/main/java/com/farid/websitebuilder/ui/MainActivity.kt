package com.farid.websitebuilder.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognizerIntent
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.farid.websitebuilder.R
import com.google.android.material.tabs.TabLayout
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/**
 * মূল স্ক্রিন (S9): ড্রয়ারে সেশন, ট্যাব চ্যাট/প্রিভিউ/ফাইল/ব্রাউজার/কী/কানেক্টর,
 * ট্যাবের উপরে পিন করা লাইভ কল প্যানেল, মোড বাছাই, মাইক+পাঠান কম্পোজার।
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
 *    status, step_id, options (StringArray)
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
 *  - AndroidManifest-এ .ui.MainActivity (launcher), .bg.AgentWorkService ও
 *    .bg.LiveCallService ঘোষিত আছে (ম্যানিফেস্ট স্লাইসে আছে)।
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

    private lateinit var chatAdapter: ChatAdapter
    private lateinit var sessionAdapter: SessionAdapter

    private val sessions = mutableListOf<UiSession>()
    private var currentSessionId: String = ""
    private var currentMode: String = MODE_CODER
    private var agentWorking = false

    // লাইভ কল অবস্থা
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
    private var previewFragment: PreviewFragment? = null

    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }

    private val eventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent ?: return
            when (intent.action) {
                ACTION_AGENT_EVENT -> onAgentEvent(intent)
                ACTION_SESSIONS_CHANGED -> onSessionsChanged(intent)
                ACTION_CALL_STATE -> onCallState(intent)
                ACTION_PREVIEW_REFRESH -> previewFragment?.refresh()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        drawer = findViewById(R.id.drawerLayout)
        tabLayout = findViewById(R.id.tabLayout)
        rvChat = findViewById(R.id.rvChat)
        emptyChat = findViewById(R.id.emptyChat)
        etComposer = findViewById(R.id.etComposer)
        btnSend = findViewById(R.id.btnSend)
        tvStatus = findViewById(R.id.tvStatus)
        tvTitle = findViewById(R.id.tvTitle)

        loadSessions()
        setupChat()
        setupDrawer()
        setupTabs()
        setupModes()
        setupComposer()
        setupLiveCallPanel()
        registerEventReceiver()
        handleLaunchIntent(intent)
        selectSession(currentSessionId, closeDrawer = false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunchIntent(intent)
    }

    override fun onDestroy() {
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

    private fun sendUserText(raw: String) {
        val text = raw.trim()
        if (text.isEmpty()) return
        appendItem(
            ChatItem.Message(
                id = UUID.randomUUID().toString(),
                role = ChatItem.Role.USER,
                text = text,
            )
        )
        // প্রথম বার্তা দিয়ে সেশনের নাম হয়।
        sessions.firstOrNull { it.id == currentSessionId }?.let { session ->
            if (session.title == DEFAULT_SESSION_TITLE) {
                session.title = text.take(40)
            }
            session.updatedAt = System.currentTimeMillis()
            saveSessions()
            sessionAdapter.notifyDataSetChanged()
            tvTitle.text = session.title
        }
        setAgentWorking(true)
        // আগে broadcast: chat স্লাইস বার্তাটি SessionStore-এ তুলে রাখে
        // (AgentWorkService শুধু job_id/chat_id নেয়, payload নেয় না)।
        sendBroadcast(
            Intent(ACTION_SEND_MESSAGE)
                .setPackage(packageName)
                .putExtra(EXTRA_SESSION_ID, currentSessionId)
                .putExtra(EXTRA_TEXT, text)
                .putExtra(EXTRA_MODE, currentMode)
        )
        val sent = startAgentService(
            Intent(ACTION_AGENT_START)
                .putExtra(EXTRA_JOB_ID, UUID.randomUUID().toString())
                .putExtra(EXTRA_CHAT_ID, currentSessionId)
                .putExtra(EXTRA_LABEL, text.take(60))
                .putExtra(EXTRA_SESSION_ID, currentSessionId)
                .putExtra(EXTRA_TEXT, text)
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
            tvStatus.text = "অন্য চ্যাটে কাজ চলছে"
            return
        }
        when (intent.getStringExtra(EXTRA_TYPE)) {
            "assistant" -> {
                val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                if (text.isNotBlank()) {
                    appendItem(
                        ChatItem.Message(
                            id = UUID.randomUUID().toString(),
                            role = ChatItem.Role.ASSISTANT,
                            text = text,
                            options = intent.getStringArrayExtra(EXTRA_OPTIONS)?.toList()
                                ?: emptyList(),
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
                    )
                )
            }
            "done" -> {
                setAgentWorking(false)
                tvStatus.text = getString(R.string.agent_done)
                previewFragment?.refresh()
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
        btnSend.text = if (working) getString(R.string.stop) else getString(R.string.send)
        tvStatus.text = if (working) getString(R.string.agent_working) else ""
    }

    // ------------------------------------------------------------------ ড্রয়ার / সেশন

    private fun setupDrawer() {
        findViewById<Button>(R.id.btnMenu).setOnClickListener {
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
    }

    private fun refreshDrawerEmpty() {
        findViewById<TextView>(R.id.tvDrawerEmpty).visibility =
            if (sessions.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun newSession() {
        val session = UiSession(
            id = UUID.randomUUID().toString(),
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
        currentSessionId = session.id
        prefs.edit().putString(KEY_CURRENT_SESSION, currentSessionId).apply()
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
                sessions.removeAll { it.id == session.id }
                prefs.edit().remove(messagesKey(session.id)).apply()
                saveSessions()
                sessionAdapter.notifyDataSetChanged()
                refreshDrawerEmpty()
                if (currentSessionId == session.id) {
                    if (sessions.isEmpty()) newSession()
                    else selectSession(sessions.first().id, closeDrawer = false)
                }
            }
            .show()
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
            sessions.clear()
            sessions.addAll(incoming.sortedByDescending { it.updatedAt })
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
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
        showTab(TAB_CHAT)
    }

    private fun showTab(position: Int) {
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
        hostTabFragment(position)
    }

    /** ট্যাবের ফ্র্যাগমেন্ট প্রথমবার খোলার সময় বসে (lazy)। */
    private fun hostTabFragment(position: Int) {
        if (position == TAB_CHAT || position in hostedTabs) {
            if (position == TAB_PREVIEW) previewFragment?.refresh()
            return
        }
        hostedTabs.add(position)
        when (position) {
            TAB_PREVIEW -> {
                val fragment = PreviewFragment.newInstance()
                previewFragment = fragment
                supportFragmentManager.beginTransaction()
                    .replace(R.id.containerPreview, fragment)
                    .commitNowAllowingStateLoss()
            }
            TAB_FILES -> hostReflective(
                containerId = R.id.containerFiles,
                placeholderId = R.id.tvFilesPlaceholder,
                candidates = listOf(
                    "com.farid.websitebuilder.ui.FilesFragment",
                    "com.farid.websitebuilder.ui.ArtifactsFragment",
                ),
            )
            TAB_BROWSER -> hostReflective(
                containerId = R.id.containerBrowser,
                placeholderId = R.id.tvBrowserPlaceholder,
                candidates = listOf(
                    "com.farid.websitebuilder.browser.BrowserFragment",
                    "com.farid.websitebuilder.ui.BrowserFragment",
                ),
            )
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
        btnSend.setOnClickListener {
            if (agentWorking) {
                startAgentService(
                    Intent(ACTION_AGENT_STOP).putExtra(EXTRA_SESSION_ID, currentSessionId)
                )
                setAgentWorking(false)
                tvStatus.text = "থামানো হয়েছে"
            } else {
                val text = etComposer.text.toString()
                if (text.isBlank()) return@setOnClickListener
                etComposer.text.clear()
                sendUserText(text)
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
        val started = startNamedService(
            LIVE_CALL_SERVICE_CLASS,
            Intent(ACTION_CALL_START).putExtra(EXTRA_SESSION_ID, currentSessionId),
        )
        // সার্ভিস না থাকলেও প্যানেল কল-অবস্থা দেখায়; spoken turn টাইপ করা
        // বার্তার একই পথে যাবে — সেটা bg/chat স্লাইসের দায়িত্ব।
        callActive = true
        callMuted = false
        callStartedAtMs = System.currentTimeMillis()
        paintCallPanel()
        setCallStatus(
            if (started) getString(R.string.call_connecting)
            else "কল সার্ভিস এখনো চালু হয়নি"
        )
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
            "waking" -> setCallStatus(getString(R.string.call_waking))
            "listening" -> setCallStatus(getString(R.string.call_listening))
            "speaking" -> setCallStatus(getString(R.string.call_speaking))
            "failed" -> {
                callActive = false
                timerHandler.removeCallbacks(timerTick)
                paintCallPanel()
                setCallStatus(getString(R.string.call_failed))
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
        return try {
            ContextCompat.startForegroundService(this, serviceIntent)
            true
        } catch (_: Exception) {
            try {
                startService(serviceIntent)
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun handleLaunchIntent(intent: Intent?) {
        intent ?: return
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
        if ((intent.getBooleanExtra(EXTRA_OPEN_CALL, false) ||
                intent.getBooleanExtra("bg_open_live_call", false)) && !callActive
        ) {
            // নোটিফিকেশন থেকে এলে প্যানেলটাই সামনে থাকে; কল নিজে থেকে শুরু হয় না।
            setCallStatus(getString(R.string.call_start))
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

    private fun loadMessages(sessionId: String): List<ChatItem> {
        val result = mutableListOf<ChatItem>()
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
                    )
                )
            }
        } catch (_: Exception) {
            // নষ্ট ক্যাশ হলে খালি চ্যাট — ক্র্যাশ নয়।
        }
        return result
    }

    private fun persistMessage(item: ChatItem.Message) {
        val existing = loadMessages(currentSessionId)
            .filterIsInstance<ChatItem.Message>()
            .toMutableList()
        existing.add(item)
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
        const val EXTRA_SESSIONS_JSON = "sessions_json"
        const val EXTRA_STATE = "state"
        const val EXTRA_TRANSCRIPT = "transcript"
        const val EXTRA_CONTROL = "control"
        const val EXTRA_OPEN_TAB = "open_tab"
        const val EXTRA_OPEN_CALL = "open_call"

        private const val PREFS = "ui_main"
        private const val KEY_SESSIONS = "sessions"
        private const val KEY_CURRENT_SESSION = "current_session"
        private const val KEY_MODE = "mode"
        private const val DEFAULT_SESSION_TITLE = "নতুন চ্যাট"
        private const val MAX_CACHED_MESSAGES = 200
        private const val REQUEST_VOICE = 4101
        private const val REQUEST_MIC = 4102
    }
}
