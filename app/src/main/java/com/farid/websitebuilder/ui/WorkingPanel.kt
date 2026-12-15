package com.farid.websitebuilder.ui

import android.app.AlertDialog
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.content.res.ColorStateList
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.farid.websitebuilder.R
import com.farid.websitebuilder.agents.SliceState
import com.farid.websitebuilder.auth.AuthManager
import com.farid.websitebuilder.auth.AuthState
import com.farid.websitebuilder.bg.AgentWorkService
import com.farid.websitebuilder.bg.LiveCallService
import com.farid.websitebuilder.bg.NotificationPermission
import com.farid.websitebuilder.browser.CookieVault
import com.farid.websitebuilder.chat.ChatSync
import com.farid.websitebuilder.chat.SessionStore
import com.farid.websitebuilder.core.AgentMode
import com.farid.websitebuilder.core.Prefs
import com.farid.websitebuilder.core.Session
import com.farid.websitebuilder.core.ToolCall
import com.farid.websitebuilder.core.ToolCallStatus
import com.farid.websitebuilder.core.Wiring
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.tabs.TabLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "Is working" panel: a bottom sheet that answers, at a glance, what the
 * assistant is doing right now and what it did today.
 *
 * Header: avatar (custom photo or generated default from [AvatarStore])
 * with a working/idle status dot and an edit-avatar badge, assistant
 * name, live status line, share + close buttons.
 *
 * Tabs: Activity • 🛡 Permissions • 🖥 Browser • History • Identity.
 *
 * Everything shown is real app state, never placeholder data:
 *  - Activity: subagent slices from [Wiring.sliceStates] plus the
 *    open chat's restored persisted slices (via
 *    [WorkingPanelHooks.restoredSlices]; live rows win on duplicate
 *    ids), mapped through the existing [ActivityStep.fromSlice],
 *    persisted tool calls from
 *    the current chat session ([SessionStore]), live chat tool steps
 *    (via [WorkingPanelHooks.liveToolSteps]), live thinking rows (via
 *    [WorkingPanelHooks.liveThinking]; provider summary shown only
 *    where the provider gave one), the background agent job
 *    ([AgentWorkService.state]) and the live call
 *    ([LiveCallService.state]) — grouped Today / Yesterday / Earlier with a
 *    spinner while running, green ✓ done, red ✕ failed, ⊘ cancelled.
 *    Filter tabs (All / Thinking / Main agent / Tools / Subagents)
 *    appear when lanes mix; tool rows expand into scrubbed, capped
 *    Arguments / Result / Error sections (stored args/results are
 *    already redacted by the engine; the panel scrubs again).
 *  - Permissions: the manifest's `android.permission.*` list checked
 *    live against the system; tapping a row opens app settings.
 *  - Browser: the browser tab's controller state (via
 *    [WorkingPanelHooks.browserState], because `Wiring`'s controller is
 *    private) plus cookie-vault counts/domains (values are never read).
 *  - History: chat sessions from [SessionStore], newest first.
 *  - Identity: assistant name/avatar plus Google sign-in state
 *    ([AuthManager]) and the app version.
 * Where a source has nothing yet, the tab says so honestly instead of
 * inventing rows.
 *
 * ## Hook lines for MainActivity (coordinator wires; this file edits nothing else)
 *
 * ```kotlin
 * // field (so the avatar picker launcher registers before STARTED):
 * private var workingPanel: WorkingPanelHandle? = null
 * private val avatarPicker = AvatarPickerController(this) {
 *     workingPanel?.refreshAvatar()
 * }
 *
 * // wherever the panel should open (header avatar tap / status
 * // tap / assistant bubble header tap — this panel is the ONLY
 * // place tool activity is visible; chat hides it by default):
 * chatAdapter.onAvatarClick = { showWorkingPanel() }
 * workingPanel = WorkingPanel.show(
 *     this,
 *     WorkingPanelHooks(
 *         onEditAvatarClick = { avatarPicker.showDialog() },
 *         currentSessionId = { currentSessionId },
 *         liveToolSteps = {
 *             chatAdapter.snapshot().filterIsInstance<ChatItem.ToolStep>()
 *         },
 *         liveThinking = { chatAdapter.thinkingSteps() },
 *         restoredSlices = {
 *             if (restoredSliceSessionId == currentSessionId) {
 *                 restoredSliceStates
 *             } else {
 *                 emptyList()
 *             }
 *         },
 *         browserState = {
 *             browserFragment?.controller?.let { ctrl ->
 *                 WorkingBrowserState(
 *                     url = ctrl.currentUrl,
 *                     title = ctrl.currentTitle,
 *                     paused = ctrl.paused,
 *                     canGoBack = ctrl.canGoBack,
 *                     canGoForward = ctrl.canGoForward,
 *                     actionsUsed = ctrl.actionsUsed,
 *                     actionsRemaining = ctrl.actionsRemaining,
 *                 )
 *             }
 *         },
 *         onOpenBrowserTab = { tabLayout.getTabAt(TAB_BROWSER)?.select() },
 *         onSessionClick = { sessionId ->
 *             selectSession(sessionId, closeDrawer = true)
 *             tabLayout.getTabAt(TAB_CHAT)?.select()
 *         },
 *     ),
 * )
 * ```
 *
 * All hooks are optional: with none supplied the panel still shows real
 * slices/permissions/history/identity and honest empty states for the
 * browser and avatar editing. Sign-in/out buttons appear only when
 * [WorkingPanelHooks.onSignInClick] / [WorkingPanelHooks.onSignOutClick]
 * are supplied, because the account-picker flow belongs to the activity.
 */

/** The panel's five tabs, in display order. */
// labelBn is a legacy property name; the labels are English.
enum class WorkingTab(val labelBn: String) {
    ACTIVITY("Activity"),
    PERMISSIONS("🛡 Permissions"),
    BROWSER("🖥 Browser"),
    HISTORY("History"),
    IDENTITY("Identity"),
}

/**
 * Snapshot of the browser tab, supplied by the coordinator from
 * `BrowserFragment.controller` (see hook lines above). Counts only —
 * never page content or cookie values.
 */
data class WorkingBrowserState(
    val url: String?,
    val title: String?,
    /** True while the user has taken over and agent actions are paused. */
    val paused: Boolean,
    val canGoBack: Boolean,
    val canGoForward: Boolean,
    val actionsUsed: Int,
    val actionsRemaining: Int,
)

/** Optional callbacks into the hosting activity. All default to absent. */
class WorkingPanelHooks(
    /** Edit-avatar badge / avatar tap. Null → honest "not wired yet" toast. */
    val onEditAvatarClick: (() -> Unit)? = null,
    /** Assistant name changed in the Identity tab; refresh other surfaces. */
    val onIdentityChanged: (() -> Unit)? = null,
    /**
     * Extra sessions merged into History (e.g. the host's UI-only
     * empty chats, which SessionStore does not know yet). Store rows
     * win on duplicate ids.
     */
    val sessionsProvider: (() -> List<Session>)? = null,
    /** Current chat session id, for its persisted tool calls + history badge. */
    val currentSessionId: () -> String = { "" },
    /** Live tool-step cards currently in the chat list. */
    val liveToolSteps: () -> List<ChatItem.ToolStep> = { emptyList() },
    /** Live thinking rows currently in the chat list. */
    val liveThinking: () -> List<ChatItem.Thinking> = { emptyList() },
    /**
     * Persisted slice rows restored for the open chat (chat reopened
     * after the live batch lingered out / process death). Merged
     * under live slices; rows whose [SliceState.sessionId] is not
     * the open chat are dropped here regardless of the host.
     */
    val restoredSlices: () -> List<SliceState> = { emptyList() },
    /** Browser tab state, or null when the tab has not been hosted yet. */
    val browserState: () -> WorkingBrowserState? = { null },
    /** "Go to browser tab" button. Null → button hidden. */
    val onOpenBrowserTab: (() -> Unit)? = null,
    /** History row tap (panel dismisses itself first). Null → toast. */
    val onSessionClick: ((String) -> Unit)? = null,
    /** Identity tab sign-in button. Null → button hidden, note shown. */
    val onSignInClick: (() -> Unit)? = null,
    /** Identity tab sign-out button. Null → button hidden. */
    val onSignOutClick: (() -> Unit)? = null,
    /** Share button override. Null → built-in text share sheet. */
    val onShareClick: (() -> Unit)? = null,
    /**
     * Cookie-vault uid. Must match the uid the browser tab was hosted
     * with (`BrowserFragment.newInstance(uid = "local")` today).
     */
    val cookieVaultUid: String = "local",
)

/** Handle returned by [WorkingPanel.show] so the coordinator can refresh it. */
class WorkingPanelHandle internal constructor(
    val dialog: BottomSheetDialog,
    private val panel: WorkingPanelView,
) {
    val isShowing: Boolean get() = dialog.isShowing

    /** Re-read the avatar + name (call after the avatar picker imports). */
    fun refreshAvatar() = panel.refreshAvatar()

    /** Re-read every data source and re-render. */
    fun refresh() = panel.refreshAll()

    fun selectTab(tab: WorkingTab) = panel.selectTab(tab)

    fun dismiss() {
        if (dialog.isShowing) dialog.dismiss()
    }
}

object WorkingPanel {

    /**
     * The process-wide [AuthManager.shared]: constructing one
     * registers a Firebase auth listener and re-scopes keys, so the
     * panel must never own a second instance (pass-4 auth wiring).
     */
    internal fun auth(context: Context): AuthManager =
        AuthManager.shared(context)

    /**
     * Show the panel as a bottom sheet over [activity]. Live sources
     * (slices, agent job, live call) keep it updated while it is open;
     * collectors are cancelled on dismiss.
     */
    fun show(
        activity: AppCompatActivity,
        hooks: WorkingPanelHooks = WorkingPanelHooks(),
        initialTab: WorkingTab = WorkingTab.ACTIVITY,
    ): WorkingPanelHandle {
        val panel = WorkingPanelView(activity, hooks, initialTab)
        val dialog = BottomSheetDialog(activity)
        panel.onCloseRequest = { dialog.dismiss() }
        dialog.setContentView(panel.root)
        dialog.setOnDismissListener { panel.onDismissed() }
        dialog.behavior.apply {
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
            isFitToContents = true
        }
        if (!activity.isFinishing && !activity.isDestroyed) {
            dialog.show()
            panel.onShown()
        }
        return WorkingPanelHandle(dialog, panel)
    }
}

/**
 * The sheet's view tree + state. Built entirely in code (no new layout
 * resources), styled from the app palette in `res/values/colors.xml`.
 */
internal class WorkingPanelView(
    private val activity: AppCompatActivity,
    private val hooks: WorkingPanelHooks,
    initialTab: WorkingTab,
) {
    private val context: Context get() = activity

    val root: LinearLayout

    private val avatarImage: ImageView
    private val statusDot: View
    private val headerSpinner: ProgressBar
    private val nameView: TextView
    private val statusView: TextView
    private val subStatusView: TextView
    private val tabLayout: TabLayout
    private val scrollView: ScrollView
    private val contentColumn: LinearLayout
    private lateinit var closeButton: TextView

    /** Dismiss the owning dialog (wired by [WorkingPanel.show]). */
    var onCloseRequest: (() -> Unit)? = null

    private var currentTab: WorkingTab = initialTab
    /** Full merged list (counts/share use this; rendering caps rows). */
    private var tasks: List<WorkingTask> = emptyList()
    private var persistedToolTasks: List<WorkingTask> = emptyList()
    private var persistedSessionId: String? = null
    private var refreshJob: Job? = null
    private var renderJob: Job? = null
    /** Uptime of the last collector render; throttle window anchor. */
    private var lastRenderAtMs = 0L
    // Activity content rebuilds at most 1x/s while streaming
    // (pass-4 M4); the header still updates every 250ms.
    private var lastActivityRenderAtMs = 0L
    private var activityRenderPending = false
    // Rows rendered by default; "show more" raises it (pass-4 M4).
    private var activityRowLimit = MAX_TASKS
    private var avatarLoadGeneration = 0
    /** Running rows' subtitle views, updated in place on tick (H3). */
    private val elapsedViews =
        mutableListOf<Triple<TextView, WorkingTask, String>>()
    private var sessions: List<Session> = emptyList()
    // Pass-5 L6: last merged-source fingerprint; rebuildTasks is
    // skipped when nothing it merges actually changed (the 250ms
    // header throttle otherwise re-mapped every slice 4x/s).
    private var lastTasksFingerprint: List<Any?>? = null
    private var cookieStatus: CookieVault.Status? = null
    /** Activity filter tab; null = All lanes. */
    private var activityLane: ActivityStepKind? = null
    private var dataLoaded = false
    private val expandedIds = mutableSetOf<String>()
    private var lastBrowserSnapshot: String? = null
    private val jobs = mutableListOf<Job>()
    private var dismissed = false

    init {
        root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii = floatArrayOf(
                    dp(24).toFloat(), dp(24).toFloat(),
                    dp(24).toFloat(), dp(24).toFloat(),
                    0f, 0f, 0f, 0f,
                )
                setColor(color(R.color.surface))
            }
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (context.resources.displayMetrics.heightPixels * 0.84f).toInt(),
            )
        }

        // Drag handle.
        root.addView(
            View(context).apply {
                background = rounded(color(R.color.surface_container_highest), 2)
            },
            LinearLayout.LayoutParams(dp(40), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(10)
                bottomMargin = dp(4)
            },
        )

        // ---------------------------------------------------------- header
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(12), dp(8))
        }

        val avatarFrame = FrameLayout(context)
        avatarImage = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            // Circular like the generated default, not square corners.
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
            clipToOutline = true
            contentDescription = "Assistant picture — tap to change"
            isClickable = true
            isFocusable = true
            setOnClickListener { onEditAvatar() }
        }
        avatarFrame.addView(
            avatarImage,
            FrameLayout.LayoutParams(dp(60), dp(60), Gravity.TOP or Gravity.START),
        )
        statusDot = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color(R.color.text_hint))
                setStroke(dp(2), color(R.color.surface))
            }
        }
        avatarFrame.addView(
            statusDot,
            FrameLayout.LayoutParams(dp(16), dp(16), Gravity.TOP or Gravity.END),
        )
        val editBadge = TextView(context).apply {
            text = "✎"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(color(R.color.on_primary))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color(R.color.primary))
                setStroke(dp(2), color(R.color.surface))
            }
            contentDescription = "Change avatar"
            isClickable = true
            isFocusable = true
            setOnClickListener { onEditAvatar() }
        }
        avatarFrame.addView(
            editBadge,
            FrameLayout.LayoutParams(dp(32), dp(32), Gravity.BOTTOM or Gravity.END),
        )
        header.addView(
            avatarFrame,
            LinearLayout.LayoutParams(dp(68), dp(68)),
        )

        val nameColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
        }
        nameView = TextView(context).apply {
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.text_primary))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        statusView = TextView(context).apply {
            textSize = 13f
            setTextColor(color(R.color.text_secondary))
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        subStatusView = TextView(context).apply {
            textSize = 12f
            setTextColor(color(R.color.text_hint))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        nameColumn.addView(nameView)
        nameColumn.addView(statusView)
        nameColumn.addView(subStatusView)
        header.addView(
            nameColumn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )

        // Live spinner beside the name while anything runs, so
        // "is working" is motion, not only a coloured dot.
        headerSpinner = ProgressBar(context).apply {
            isIndeterminate = true
            indeterminateTintList =
                ColorStateList.valueOf(color(R.color.success))
            visibility = View.GONE
            contentDescription = "Working"
        }
        header.addView(
            headerSpinner,
            LinearLayout.LayoutParams(dp(22), dp(22)).apply {
                marginEnd = dp(8)
            },
        )

        val shareButton = MaterialButton(context).apply {
            text = "Share"
            textSize = 13f
            isAllCaps = false
            cornerRadius = dp(14)
            strokeWidth = dp(1)
            strokeColor = ColorStateList.valueOf(color(R.color.outline_variant))
            backgroundTintList = ColorStateList.valueOf(color(R.color.surface_container_low))
            setTextColor(color(R.color.primary))
            contentDescription = "Share today's tasks"
            setOnClickListener { onShare() }
        }
        header.addView(
            shareButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(48),
            ).apply { marginEnd = dp(4) },
        )

        closeButton = TextView(context).apply {
            text = "✕"
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(color(R.color.text_secondary))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color(R.color.surface_container_high))
            }
            contentDescription = "Close"
            isClickable = true
            isFocusable = true
            setOnClickListener { dismissSheet() }
        }
        header.addView(closeButton, LinearLayout.LayoutParams(dp(48), dp(48)))
        root.addView(header)

        // ------------------------------------------------------------ tabs
        tabLayout = TabLayout(context).apply {
            tabMode = TabLayout.MODE_SCROLLABLE
            setBackgroundColor(color(R.color.surface))
            setTabTextColors(color(R.color.text_secondary), color(R.color.primary))
            setSelectedTabIndicatorColor(color(R.color.primary))
            isTabIndicatorFullWidth = false
        }
        for (tab in WorkingTab.entries) {
            tabLayout.addTab(tabLayout.newTab().setText(tab.labelBn))
        }
        tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                currentTab = WorkingTab.entries[tab.position]
                renderContent()
            }

            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
        root.addView(
            tabLayout,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        root.addView(
            View(context).apply { setBackgroundColor(color(R.color.divider)) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)),
        )

        // --------------------------------------------------------- content
        contentColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(24))
        }
        scrollView = ScrollView(context).apply {
            isFillViewport = true
            addView(
                contentColumn,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        root.addView(
            scrollView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
            ),
        )

        refreshAvatar()
        rebuildTasks()
        renderHeader()
        // Select the initial tab without firing a redundant render first.
        tabLayout.getTabAt(initialTab.ordinal)?.select()
        renderContent()
    }

    /** Called by [WorkingPanel.show] once the dialog is actually showing. */
    fun onShown() {
        refreshAll()
        observeLiveSources()
    }

    fun onDismissed() {
        dismissed = true
        jobs.forEach { it.cancel() }
        jobs.clear()
    }

    fun selectTab(tab: WorkingTab) {
        tabLayout.getTabAt(tab.ordinal)?.select()
    }

    // ------------------------------------------------------------ lifecycle

    /** Re-read disk-backed sources (sessions, tool calls, cookies). */
    fun refreshAll() {
        if (dismissed) return
        runCatching { WorkingPanel.auth(context).refreshState() }
        val sessionId = hooks.currentSessionId().ifBlank {
            Prefs.get(context).activeSessionId
        }
        // Cancel/replace: a slower older load must not overwrite a
        // newer one; prune finished jobs so the list cannot grow.
        refreshJob?.cancel()
        jobs.removeAll { it.isCompleted }
        val job = activity.lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                // Owner-filtered: history must not show another
                // account's chats after an account switch.
                val stored = runCatching {
                    ChatSync(context)
                        .visibleSessions()
                }.getOrDefault(emptyList())
                val extra = runCatching {
                    hooks.sessionsProvider?.invoke().orEmpty()
                }.getOrDefault(emptyList())
                // Provider rows owner-checked too (pass-5 H4/M11):
                // a provider merge must not re-list foreign chats
                // the visibleSessions filter just removed.
                val sync = ChatSync(context)
                val storedIds = stored.map { it.id }.toSet()
                val extraOwners = runCatching {
                    sync.ownerHashesOf(
                        extra.map { it.id }.filter { it !in storedIds },
                    )
                }.getOrDefault(emptyMap())
                val mine = runCatching { sync.currentOwnerHash() }
                    .getOrNull()
                val visibleExtra = extra.filter { session ->
                    session.id in storedIds ||
                        extraOwners[session.id]?.let { owner ->
                            owner.isBlank() ||
                                (mine != null && owner == mine)
                        } == true
                }
                val allSessions = (stored + visibleExtra)
                    .distinctBy { it.id }
                    .sortedByDescending { it.updatedAtMs }
                val toolTasks = if (sessionId.isBlank()) {
                    emptyList()
                } else {
                    // H4 gate: tool tasks are transcript content —
                    // foreign/deleted chat yields none.
                    runCatching {
                        if (!sync.canOpenChat(sessionId)) {
                            emptyList()
                        } else {
                            sync.storedMessagesForCurrentAccount(
                                sessionId,
                            )
                                .flatMap { message ->
                                    message.toolCalls
                                }
                                .takeLast(MAX_TOOL_TASKS)
                                .map { it.toWorkingTask() }
                        }
                    }.getOrDefault(emptyList())
                }
                val cookies = runCatching {
                    CookieVault(context, hooks.cookieVaultUid).status()
                }.getOrNull()
                Triple(allSessions, toolTasks, cookies)
            }
            if (dismissed) return@launch
            sessions = loaded.first
            persistedToolTasks = loaded.second
            persistedSessionId = sessionId
            cookieStatus = loaded.third
            dataLoaded = true
            rebuildTasks()
            renderHeader()
            renderContent()
        }
        refreshJob = job
        jobs += job
    }

    /**
     * Throttled collector render (leading + trailing, pass-3 M4):
     * emissions can arrive per tool step, and pure debounce starved
     * the header/Activity for as long as they kept coming faster
     * than 250ms. Now the first emission after a quiet window
     * renders immediately, emissions inside the window coalesce
     * into ONE trailing render at the window's end (never pushed
     * back by later emissions), so the panel updates at least
     * every 250ms and at most every 250ms.
     */
    private fun scheduleRender() {
        if (dismissed) return
        if (renderJob?.isActive == true) return // trailing render queued
        val now = SystemClock.uptimeMillis()
        val waitMs = RENDER_THROTTLE_MS - (now - lastRenderAtMs)
        if (waitMs <= 0L) {
            lastRenderAtMs = now
            doRender()
            return
        }
        val job = activity.lifecycleScope.launch {
            delay(waitMs)
            if (dismissed) return@launch
            lastRenderAtMs = SystemClock.uptimeMillis()
            doRender()
        }
        renderJob = job
        jobs.removeAll { it.isCompleted }
        jobs += job
    }

    private fun doRender() {
        checkSessionChanged()
        rebuildTasks()
        renderHeader()
        if (currentTab == WorkingTab.ACTIVITY) {
            val now = SystemClock.uptimeMillis()
            if (now - lastActivityRenderAtMs >= ACTIVITY_RENDER_MS) {
                renderContent(keepScroll = true)
            } else {
                // Flushed by the 1s ticker so the final state of a
                // burst still lands without another emission.
                activityRenderPending = true
            }
        }
    }

    /** Chat switched while panel open: drop stale persisted tasks. */
    private fun checkSessionChanged() {
        val loadedId = persistedSessionId ?: return
        val currentId = runCatching { hooks.currentSessionId() }
            .getOrDefault("")
            .ifBlank { Prefs.get(context).activeSessionId }
        if (currentId.isNotBlank() && currentId != loadedId) {
            persistedToolTasks = emptyList()
            persistedSessionId = null
            refreshAll()
        }
    }

    /** Keep header + Activity live while the sheet is open. */
    private fun observeLiveSources() {
        jobs += activity.lifecycleScope.launch {
            Wiring.sliceStates.collect {
                if (!dismissed) scheduleRender()
            }
        }
        jobs += activity.lifecycleScope.launch {
            AgentWorkService.state.collect {
                if (!dismissed) scheduleRender()
            }
        }
        jobs += activity.lifecycleScope.launch {
            LiveCallService.state.collect {
                if (!dismissed) scheduleRender()
            }
        }
        // 1s ticker so running rows' elapsed time advances, and so
        // the Browser tab does not go stale while the sheet is open
        // (re-render only when the snapshot actually changed, to
        // avoid rebuilding the view tree every second).
        jobs += activity.lifecycleScope.launch {
            while (isActive && !dismissed) {
                delay(1_000L)
                checkSessionChanged()
                // Always re-merge: live main-agent thinking/tool
                // rows have no flow of their own, and since chat
                // hides tool activity this panel is the only
                // place it is visible — a step that lands while
                // nothing was active must still appear here
                // within a second. rebuildTasks fingerprint-skips
                // when nothing changed; the view tree rebuilds
                // only when the merged list actually differs.
                run {
                    val before = tasks
                    rebuildTasks()
                    renderHeader()
                    if (tasks != before &&
                        currentTab == WorkingTab.ACTIVITY &&
                        SystemClock.uptimeMillis() -
                        lastActivityRenderAtMs >= ACTIVITY_RENDER_MS
                    ) {
                        renderContent(keepScroll = true)
                    }
                }
                // Tick updates only elapsed TextViews in place — no
                // view-tree rebuild, no scroll jump, no focus loss.
                if (currentTab == WorkingTab.ACTIVITY &&
                    elapsedViews.isNotEmpty()
                ) {
                    val now = System.currentTimeMillis()
                    for ((view, task, base) in elapsedViews) {
                        val started = task.startedAtMs ?: continue
                        view.text = base +
                            WorkingPanelData.formatElapsedBn(now - started)
                    }
                }
                if (currentTab == WorkingTab.ACTIVITY &&
                    activityRenderPending &&
                    SystemClock.uptimeMillis() - lastActivityRenderAtMs >=
                    ACTIVITY_RENDER_MS
                ) {
                    activityRenderPending = false
                    rebuildTasks()
                    renderHeader()
                    renderContent(keepScroll = true)
                }
                if (currentTab == WorkingTab.BROWSER) {
                    val snapshot = runCatching { hooks.browserState() }
                        .getOrNull()?.toString()
                    if (snapshot != lastBrowserSnapshot) {
                        lastBrowserSnapshot = snapshot
                        renderContent(keepScroll = true)
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- header

    fun refreshAvatar() {
        val name = AvatarStore.assistantDisplayName(context)
        nameView.text = name
        val generation = ++avatarLoadGeneration
        val cached = AvatarStore.peekCachedBitmap(context)
        if (cached != null) {
            avatarImage.setImageBitmap(cached)
        } else {
            // Generated default immediately; swap in the custom photo
            // when the async load lands (never blocks the sheet
            // opening). Generation guard: a clear/replace during the
            // load must not let the stale photo reappear.
            avatarImage.setImageBitmap(AvatarStore.defaultBitmap(dp(60), name))
            AvatarStore.loadCustomBitmapAsync(context) { bitmap ->
                if (!dismissed && generation == avatarLoadGeneration &&
                    bitmap != null
                ) {
                    avatarImage.setImageBitmap(bitmap)
                }
            }
        }
        if (currentTab == WorkingTab.IDENTITY) renderContent()
    }

    private fun renderHeader() {
        val now = System.currentTimeMillis()
        val agent = AgentWorkService.state.value
        val call = LiveCallService.state.value
        val working = WorkingPanelData.isWorking(tasks, agent.running)
        statusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(
                color(
                    when {
                        call.inCall -> R.color.info
                        working -> R.color.success
                        else -> R.color.text_hint
                    },
                ),
            )
            setStroke(dp(2), color(R.color.surface))
        }
        val runningTask = tasks.firstOrNull { it.status == WorkingTaskStatus.RUNNING }
        headerSpinner.visibility =
            if (working || call.inCall) View.VISIBLE else View.GONE
        headerSpinner.indeterminateTintList = ColorStateList.valueOf(
            color(if (call.inCall) R.color.info else R.color.success),
        )
        statusView.text = when {
            call.inCall -> "● On a live call" + if (call.muted) " (muted)" else ""
            working -> {
                val what = (runningTask?.title?.takeIf { it.isNotBlank() }
                    ?: agent.statusText.takeIf { it.isNotBlank() })
                    ?.let { ActivityStep.capText(it, MAX_TITLE_CHARS) }
                val elapsed = runningTask?.startedAtMs?.let { started ->
                    " • " + WorkingPanelData.formatElapsedBn(now - started)
                }.orEmpty()
                if (what != null) {
                    "● Working — $what$elapsed"
                } else {
                    "● Working$elapsed"
                }
            }
            else -> "○ Idle — waiting for a new task"
        }
        statusView.setTextColor(
            color(
                when {
                    call.inCall -> R.color.info
                    working -> R.color.success
                    else -> R.color.text_secondary
                },
            ),
        )
        val today = WorkingPanelData.todayTasks(tasks, now)
        val doneToday = today.count { it.status == WorkingTaskStatus.DONE }
        val runningToday = today.count { it.status == WorkingTaskStatus.RUNNING }
        subStatusView.text = when {
            today.isEmpty() -> "No tasks yet today"
            runningToday > 0 ->
                countLabel(doneToday, "task") + " done today, " +
                    WorkingPanelData.bnNumber(runningToday) + " running"
            else -> countLabel(doneToday, "task") + " done today"
        }
        // Running-count badge on the Activity tab.
        val activityTab = tabLayout.getTabAt(WorkingTab.ACTIVITY.ordinal)
        val runningCount = tasks.count { it.status == WorkingTaskStatus.RUNNING }
        if (runningCount > 0) {
            activityTab?.orCreateBadge?.number = runningCount
        } else {
            activityTab?.removeBadge()
        }
        root.contentDescription =
            "${nameView.text}: ${statusView.text}. ${subStatusView.text}"
    }

    private fun onEditAvatar() {
        val hook = hooks.onEditAvatarClick
        if (hook != null) {
            hook()
        } else {
            toast("Changing the avatar is not connected in this panel yet")
        }
    }

    /**
     * Rename the assistant (Prefs.assistantName). The name was shown
     * in the header/identity tab and drives the default avatar's
     * initial, but nothing in the app could change it. Blank resets
     * to the default name.
     */
    private fun showRenameDialog() {
        if (activity.isFinishing || activity.isDestroyed) return
        val prefs = Prefs.get(context)
        val input = EditText(context).apply {
            filters = arrayOf(InputFilter.LengthFilter(MAX_NAME_CHARS))
            hint = AvatarStore.DEFAULT_NAME_BN
            setText(prefs.assistantName)
            setSelection(text.length)
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            contentDescription = "Assistant name"
        }
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(input)
        }
        AlertDialog.Builder(context)
            .setTitle("Assistant name")
            .setMessage(
                "Leave it blank to use the default name " +
                    "“${AvatarStore.DEFAULT_NAME_BN}”. The default " +
                    "picture's letter will also change with the name."
            )
            .setView(container)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                prefs.assistantName =
                    input.text.toString().trim().take(MAX_NAME_CHARS)
                refreshAvatar()
                renderHeader()
                if (currentTab == WorkingTab.IDENTITY) renderContent()
                hooks.onIdentityChanged?.invoke()
                toast("Assistant name saved")
            }
            .show()
    }

    private fun onShare() {
        val hook = hooks.onShareClick
        if (hook != null) {
            hook()
            return
        }
        val name = AvatarStore.assistantDisplayName(context)
        val text = WorkingPanelData.shareSummaryBn(
            name, tasks, System.currentTimeMillis(),
        )
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "$name — Today's tasks")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        runCatching {
            activity.startActivity(Intent.createChooser(send, "Share"))
        }.onFailure { toast("No app found to share with") }
    }

    // ------------------------------------------------------------- task merge

    /**
     * Merge every real task source into one list. Order of preference on
     * duplicate ids: slices, live steps, persisted tool calls, then the
     * synthetic agent-job / live-call rows (only when nothing more
     * specific already represents that work).
     */
    private fun rebuildTasks() {
        // Slices belong to one chat: another chat's subagents must
        // not render as this chat's activity (live/persisted rows
        // are already open-chat only). A blank session id (no chat
        // open, e.g. mid-delete/merge, or an unwired host) is
        // isolated too: sliceStatesForSession(blank) is empty, so
        // no chat's slices leak into a blank session.
        val panelSessionId = runCatching { hooks.currentSessionId() }
            .getOrDefault("")
        val slices = Wiring.sliceStatesForSession(
            Wiring.sliceStates.value, panelSessionId,
        )
        // Restored rows are host-supplied: re-check ownership here
        // so a stale restore for a chat the user already left (or
        // any row while the session is blank) never renders.
        val restoredSlices = if (panelSessionId.isBlank()) {
            emptyList()
        } else {
            runCatching { hooks.restoredSlices() }
                .getOrDefault(emptyList())
                .filter { it.sessionId == panelSessionId }
        }
        val liveStepsSnapshot = runCatching { hooks.liveToolSteps() }
            .getOrDefault(emptyList())
        val liveThinkingSnapshot = runCatching { hooks.liveThinking() }
            .getOrDefault(emptyList())
        val agentSnapshot = AgentWorkService.state.value
        val callSnapshot = LiveCallService.state.value
        val fingerprint = listOf<Any?>(
            panelSessionId, slices, restoredSlices, liveStepsSnapshot,
            liveThinkingSnapshot, persistedToolTasks, agentSnapshot,
            callSnapshot, sessions,
        )
        if (fingerprint == lastTasksFingerprint) return
        val merged = LinkedHashMap<String, WorkingTask>()

        // Thinking first: it is what the assistant is doing right
        // now, so the header status/elapsed should name it.
        for (thinking in liveThinkingSnapshot) {
            val task = thinking.toWorkingTask()
            merged.putIfAbsent(task.id, task)
        }

        for (slice in slices) {
            val task = slice.toWorkingTask()
            merged.putIfAbsent(task.id, task)
        }

        // Restored persisted slices under live ones: same
        // batch-qualified id, so a still-live row wins and the
        // restored copy only fills chats with no live batch.
        for (slice in restoredSlices) {
            val task = slice.toWorkingTask()
            merged.putIfAbsent(task.id, task)
        }

        for (step in liveStepsSnapshot) {
            // Finished live cards duplicate the persisted tool calls once
            // those are loaded; keep live rows only while they run (or
            // when there is no persisted history to duplicate).
            val isRunning = step.status == ChatItem.ToolStatus.RUNNING &&
                !step.cancelled
            if (!isRunning && persistedToolTasks.isNotEmpty()) continue
            val task = step.toWorkingTask()
            merged.putIfAbsent(task.id, task)
        }

        for (task in persistedToolTasks) {
            merged.putIfAbsent(task.id, task)
        }

        val agent = agentSnapshot
        val anyRunning = merged.values.any {
            it.status == WorkingTaskStatus.RUNNING
        }
        if (agent.running && !anyRunning) {
            val sessionTitle = sessions.firstOrNull { it.id == agent.chatId }
                ?.title?.takeIf { it.isNotBlank() }
                ?.let { ActivityStep.capText(it, MAX_TITLE_CHARS) }
            val task = WorkingTask(
                id = "agent-job-${agent.jobId ?: "current"}",
                // Pass-5 L6: cap at the mapping boundary.
                title = agent.statusText.takeIf { it.isNotBlank() }
                    ?.let { ActivityStep.capText(it, MAX_TITLE_CHARS) }
                    ?: "Working",
                subtitle = sessionTitle ?: "Main agent",
                status = WorkingTaskStatus.RUNNING,
            )
            merged.putIfAbsent(task.id, task)
        }

        val call = callSnapshot
        if (call.inCall) {
            val task = WorkingTask(
                id = "live-call",
                title = "Live call",
                subtitle = if (call.muted) "Call in progress (muted)" else "Call in progress",
                status = WorkingTaskStatus.RUNNING,
                startedAtMs = call.startedAtWallMs.takeIf { it > 0L },
            )
            merged.putIfAbsent(task.id, task)
        }

        // Keep the FULL list for header/badge/share counts (M10);
        // renderActivity caps rendered rows + shows a "+more" row.
        tasks = merged.values.sortedWith(
            compareByDescending<WorkingTask> {
                it.status == WorkingTaskStatus.RUNNING
            }.thenByDescending { it.sortTimeMs ?: Long.MAX_VALUE },
        )
        expandedIds.retainAll(tasks.map { it.id }.toSet())
        // Pass-5 L6: a raised show-more limit must not make every
        // later render rebuild 180 cards; reset once the task set
        // shrinks back to the default window (incl. empty).
        if (tasks.size <= MAX_TASKS) activityRowLimit = MAX_TASKS
        // Only after a successful merge: a throw above must not
        // make the next call skip a rebuild that never landed.
        lastTasksFingerprint = fingerprint
    }

    private fun com.farid.websitebuilder.agents.SliceState.toWorkingTask(): WorkingTask {
        // Reuse the ActivityFeed mapping so both surfaces agree.
        val step = ActivityStep.fromSlice(this)
        return WorkingTask(
            // Batch-qualified: duplicate slice ids in two batches
            // must not collide, and stop routes to the right batch.
            id = "slice-$qualifiedId",
            title = step.title,
            subtitle = buildSliceSubtitleBn(
                agentLabel = step.agentLabel,
                toolLabel = currentTool?.takeIf { it.isNotBlank() }
                    ?.let { WorkingPanelData.toolLabelBn(it) },
                detail = detail,
                trainsOnPrompts = trainsOnPrompts,
                maxChars = MAX_SUBTITLE_CHARS,
            ),
            status = when (step.status) {
                ActivityStepStatus.QUEUED -> WorkingTaskStatus.QUEUED
                ActivityStepStatus.RUNNING -> WorkingTaskStatus.RUNNING
                ActivityStepStatus.DONE -> WorkingTaskStatus.DONE
                ActivityStepStatus.FAILED -> WorkingTaskStatus.FAILED
                ActivityStepStatus.CANCELLED -> WorkingTaskStatus.CANCELLED
                ActivityStepStatus.INFO -> WorkingTaskStatus.INFO
            },
            startedAtMs = step.startedAtMs,
            finishedAtMs = step.finishedAtMs,
            detail = ActivityStep.capText(
                listOfNotNull(
                    step.detail.takeIf { it.isNotBlank() },
                    step.error?.takeIf { it.isNotBlank() }
                        ?.let { "Problem: $it" },
                ).joinToString("\n"),
                MAX_DETAIL_CHARS,
            ),
        )
    }

    private fun ToolCall.toWorkingTask(): WorkingTask = WorkingTask(
        id = "tool-$id",
        title = WorkingPanelData.toolLabelBn(name),
        subtitle = listOfNotNull(
            name.takeIf { it.isNotBlank() },
            summary.takeIf { it.isNotBlank() }
                ?.let { ActivityStep.capText(it, MAX_SUBTITLE_CHARS) },
        ).joinToString(" • ").ifBlank { "Tool call" },
        status = when (status) {
            ToolCallStatus.PENDING -> WorkingTaskStatus.QUEUED
            ToolCallStatus.RUNNING -> WorkingTaskStatus.RUNNING
            ToolCallStatus.SUCCEEDED -> WorkingTaskStatus.DONE
            ToolCallStatus.FAILED -> WorkingTaskStatus.FAILED
            ToolCallStatus.CANCELLED -> WorkingTaskStatus.CANCELLED
        },
        startedAtMs = startedAtMs.takeIf { it > 0L },
        finishedAtMs = finishedAtMs.takeIf { it > 0L },
        // Expandable name/args/result (audit A3). Stored
        // argumentsJson/resultJson are already redacted + capped by
        // the engine before persistence; activitySectionsText
        // scrubs obvious secret shapes again and caps each section,
        // so a whole file body can never paint unbounded.
        detail = activitySectionsText(
            listOf(
                "Tool" to name,
                "Summary" to summary.takeIf {
                    it.length > DETAIL_MIN_CHARS
                }.orEmpty(),
                "Arguments (redacted)" to argumentsJson.takeIf {
                    it.isNotBlank() && it.trim() != "{}"
                }.orEmpty(),
                "Result" to resultJson.orEmpty(),
            ),
            maxCharsPerSection = MAX_DETAIL_CHARS,
        ),
    )

    private fun ChatItem.ToolStep.toWorkingTask(): WorkingTask = WorkingTask(
        id = "live-$id",
        // Pass-5 L6: cap at the mapping boundary like detail.
        title = ActivityStep.capText(title, MAX_TITLE_CHARS),
        subtitle = ActivityStep.capText(
            listOfNotNull(
                agentLabel.takeIf { it.isNotBlank() },
                toolName.takeIf { it.isNotBlank() },
                errorSummary.ifBlank { detail }
                    .takeIf { it.isNotBlank() },
                if (trainsOnPrompts) {
                    ActivityStep.TRAINS_LABEL_BN
                } else {
                    null
                },
            ).joinToString(" • "),
            MAX_SUBTITLE_CHARS,
        ),
        status = when {
            cancelled -> WorkingTaskStatus.CANCELLED
            status == ChatItem.ToolStatus.RUNNING ->
                WorkingTaskStatus.RUNNING
            status == ChatItem.ToolStatus.DONE -> WorkingTaskStatus.DONE
            status == ChatItem.ToolStatus.FAILED ->
                WorkingTaskStatus.FAILED
            else -> WorkingTaskStatus.INFO
        },
        startedAtMs = startedAtMs,
        finishedAtMs = finishedAtMs,
        detail = activitySectionsText(
            listOf(
                "Tool" to toolName,
                "Arguments" to argumentsSummary,
                "Result" to resultSummary,
                "Error" to errorSummary,
                (if (status == ChatItem.ToolStatus.FAILED &&
                    errorSummary.isBlank()
                ) {
                    "Error"
                } else {
                    "Detail"
                }) to detail.takeIf {
                    it.isNotBlank() && it != errorSummary &&
                        it != resultSummary
                }.orEmpty(),
            ),
            maxCharsPerSection = MAX_DETAIL_CHARS,
        ),
    )

    private fun ChatItem.Thinking.toWorkingTask(): WorkingTask {
        val now = System.currentTimeMillis()
        val elapsed = elapsedMs(now)
        return WorkingTask(
            id = "thinking-$id",
            title = ActivityStep.capText(
                when {
                    cancelled -> "Cancelled"
                    failed -> "Thinking failed"
                    isRunning -> label.ifBlank { phase.label }
                    elapsed != null -> "Thought for " +
                        WorkingPanelData.formatElapsedBn(elapsed)
                    else -> label.ifBlank { phase.label }
                },
                MAX_TITLE_CHARS,
            ),
            subtitle = ActivityStep.capText(
                listOfNotNull(
                    agentLabel.takeIf { it.isNotBlank() }
                        ?: "Main agent",
                    modelLabel.takeIf { it.isNotBlank() },
                    summary.lineSequence().firstOrNull()
                        ?.takeIf { it.isNotBlank() },
                    if (trainsOnPrompts) {
                        ActivityStep.TRAINS_LABEL_BN
                    } else {
                        null
                    },
                ).joinToString(" • "),
                MAX_SUBTITLE_CHARS,
            ),
            status = when {
                cancelled -> WorkingTaskStatus.CANCELLED
                failed -> WorkingTaskStatus.FAILED
                isRunning -> WorkingTaskStatus.RUNNING
                else -> WorkingTaskStatus.DONE
            },
            startedAtMs = startedAtMs,
            finishedAtMs = finishedAtMs,
            // Provider summary only where given; blank summary
            // yields no expansion rather than invented text.
            detail = activitySectionsText(
                listOf(
                    "Thinking summary" to summary,
                    "Error" to errorSummary,
                ),
                maxCharsPerSection = MAX_DETAIL_CHARS * 2,
            ),
        )
    }

    // -------------------------------------------------------------- rendering

    private fun renderContent(keepScroll: Boolean = false) {
        if (currentTab == WorkingTab.ACTIVITY) {
            lastActivityRenderAtMs = SystemClock.uptimeMillis()
            activityRenderPending = false
        }
        val scrollY = if (keepScroll) scrollView.scrollY else 0
        elapsedViews.clear()
        contentColumn.removeAllViews()
        when (currentTab) {
            WorkingTab.ACTIVITY -> renderActivity()
            WorkingTab.PERMISSIONS -> renderPermissions()
            WorkingTab.BROWSER -> renderBrowser()
            WorkingTab.HISTORY -> renderHistory()
            WorkingTab.IDENTITY -> renderIdentity()
        }
        if (keepScroll && scrollY > 0) {
            scrollView.post { scrollView.scrollTo(0, scrollY) }
        } else if (!keepScroll) {
            scrollView.scrollTo(0, 0)
        }
    }

    // ------------------------------------------------------------- Activity

    private fun renderActivity() {
        val now = System.currentTimeMillis()
        if (tasks.isEmpty()) {
            contentColumn.addView(
                emptyState(
                    icon = "○",
                    title = "No tasks yet today",
                    body = if (dataLoaded) {
                        "Give the assistant a task and it will show here " +
                            "step by step — what is running, what is done, " +
                            "and what failed."
                    } else {
                        "Loading task information…"
                    },
                ),
            )
            return
        }
        // Whole-batch stop: one tap stops the counted sub-tasks,
        // with confirmation — per-slice "Stop" alone meant 50
        // taps in 50-agent mode. Pass-5 M6: snapshot the exact
        // qualified ids the button counts; confirm stops exactly
        // those, never a batch another chat started meanwhile.
        val stoppableIds = stoppableSliceIds(tasks)
        if (stoppableIds.isNotEmpty()) {
            contentColumn.addView(
                actionButton(
                    // Sub-tasks, honestly: the main agent job, live
                    // call and tool steps keep running (pass-5 M6).
                    text = "Stop all sub-tasks (" +
                        WorkingPanelData.bnNumber(stoppableIds.size) + ")",
                    filled = false,
                ) { confirmStopAll(stoppableIds) },
            )
        }
        // Filter tabs when lanes mix (thinking / main / tools /
        // subagents); counts are over the full list, stop-all
        // above always counts every sub-task regardless of tab.
        val lanes = ActivityStepKind.entries.filter { lane ->
            tasks.any { taskLane(it) == lane }
        }
        if (activityLane != null && activityLane !in lanes) {
            activityLane = null
        }
        if (lanes.size > 1) {
            contentColumn.addView(activityTabs(lanes))
        } else {
            activityLane = null
        }
        val visibleTasks = activityLane?.let { lane ->
            tasks.filter { taskLane(it) == lane }
        } ?: tasks
        var budget = activityRowLimit
        for ((group, rows) in WorkingPanelData.groupTasks(visibleTasks, now)) {
            if (budget <= 0) break
            contentColumn.addView(
                sectionHeader(
                    group.labelBn + " • " + countLabel(rows.size, "task"),
                ),
            )
            for (task in rows.take(budget)) {
                contentColumn.addView(taskRow(task, now))
                budget--
            }
        }
        if (visibleTasks.size > activityRowLimit) {
            val hidden = visibleTasks.size - activityRowLimit
            contentColumn.addView(
                noteText(
                    "+ " + countLabel(hidden, "more task") +
                        " — tap to see.",
                ).apply {
                    isClickable = true
                    isFocusable = true
                    minHeight = dp(48)
                    gravity = Gravity.CENTER_VERTICAL
                    contentDescription = "Show more tasks"
                    setOnClickListener {
                        activityRowLimit += SHOW_MORE_STEP
                        renderContent(keepScroll = true)
                    }
                },
            )
        }
    }

    /** Lane of a merged task row, from its id prefix. */
    private fun taskLane(task: WorkingTask): ActivityStepKind = when {
        task.id.startsWith("thinking-") -> ActivityStepKind.THINKING
        task.id.startsWith("slice-") -> ActivityStepKind.SUBAGENT
        task.id.startsWith("tool-") || task.id.startsWith("live-") ->
            ActivityStepKind.TOOL
        else -> ActivityStepKind.MAIN
    }

    private fun activityTabs(lanes: List<ActivityStepKind>): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun tab(lane: ActivityStepKind?, label: String, count: Int) {
            val selected = activityLane == lane
            row.addView(
                TextView(context).apply {
                    text = "$label $count"
                    textSize = 12f
                    gravity = Gravity.CENTER
                    minHeight = dp(48)
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                    setTextColor(
                        color(
                            if (selected) R.color.on_primary
                            else R.color.text_secondary
                        ),
                    )
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(20).toFloat()
                        setColor(
                            color(
                                if (selected) R.color.primary
                                else R.color.surface_container
                            ),
                        )
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = dp(6) }
                    isClickable = true
                    isFocusable = true
                    contentDescription = "Show $label activity"
                    setOnClickListener {
                        activityLane = lane
                        activityRowLimit = MAX_TASKS
                        renderContent(keepScroll = true)
                    }
                },
            )
        }
        tab(null, "All", tasks.size)
        for (lane in lanes) {
            tab(
                lane,
                lane.tabLabel,
                tasks.count { taskLane(it) == lane },
            )
        }
        return HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
            addView(row)
        }
    }

    private fun confirmStopAll(stoppableIds: List<String>) {
        if (activity.isFinishing || activity.isDestroyed) return
        AlertDialog.Builder(context)
            .setTitle("সব সাব-টাস্ক বন্ধ করবেন?")
            .setMessage(
                "চলমান বা অপেক্ষায় থাকা " +
                    stoppableIds.size + "টি সাব-টাস্ক বন্ধ করা হবে। " +
                    "মূল এজেন্ট, লাইভ কল আর শেষ হয়ে যাওয়া " +
                    "টাস্কগুলো যেমন আছে তেমনই থাকবে।",
            )
            .setNegativeButton("না", null)
            .setPositiveButton("হ্যাঁ, সব বন্ধ করুন") { _, _ ->
                // Exactly the counted snapshot (pass-5 M6): slices
                // that finished meanwhile simply refuse; a batch
                // started after the dialog opened is untouched.
                var stopped = 0
                for (qualifiedId in stoppableIds) {
                    if (Wiring.stopSlice(qualifiedId)) stopped++
                }
                toast(
                    if (stopped > 0) {
                        countLabel(stopped, "sub-task") + " stopping…"
                    } else {
                        "These sub-tasks are no longer running."
                    },
                )
                // Re-render soon so the button/rows reflect the
                // cancellation even before the next emission.
                scheduleRender()
            }
            .show()
    }

    private fun taskRow(task: WorkingTask, nowMs: Long): View {
        val expanded = task.id in expandedIds
        val row = cardRow()
        row.addView(statusIcon(task.status))

        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        column.addView(
            TextView(context).apply {
                text = task.title
                textSize = 14f
                setTextColor(
                    color(
                        if (task.status == WorkingTaskStatus.QUEUED) {
                            R.color.text_secondary
                        } else {
                            R.color.text_primary
                        },
                    ),
                )
                maxLines = if (expanded) 4 else 2
                ellipsize = TextUtils.TruncateAt.END
            },
        )
        val subtitle = buildString {
            if (task.subtitle.isNotBlank()) append(task.subtitle)
            if (task.status == WorkingTaskStatus.RUNNING) {
                if (isNotEmpty()) append(" • ")
                append("Running")
                task.startedAtMs?.let { started ->
                    append(" ")
                    append(WorkingPanelData.formatElapsedBn(nowMs - started))
                }
            } else if (task.status == WorkingTaskStatus.FAILED) {
                if (isNotEmpty()) append(" • ")
                append("Failed")
            } else if (task.status == WorkingTaskStatus.CANCELLED) {
                if (isNotEmpty()) append(" • ")
                append("Cancelled")
            } else if (task.status == WorkingTaskStatus.QUEUED) {
                if (isNotEmpty()) append(" • ")
                append("Queued")
            } else if (task.status == WorkingTaskStatus.DONE) {
                val started = task.startedAtMs
                val finished = task.finishedAtMs
                if (started != null && finished != null &&
                    finished >= started
                ) {
                    if (isNotEmpty()) append(" • ")
                    append("Done ")
                    append(
                        WorkingPanelData.formatElapsedBn(
                            finished - started,
                        ),
                    )
                }
            }
        }
        if (subtitle.isNotBlank()) {
            val subtitleView = TextView(context).apply {
                text = subtitle
                textSize = 12f
                setTextColor(color(R.color.text_secondary))
                maxLines = if (expanded) 6 else 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            }
            column.addView(subtitleView)
            // Register for in-place tick updates (no rebuild per second).
            if (task.status == WorkingTaskStatus.RUNNING &&
                task.startedAtMs != null
            ) {
                val elapsed = WorkingPanelData.formatElapsedBn(
                    nowMs - task.startedAtMs,
                )
                elapsedViews.add(
                    Triple(
                        subtitleView,
                        task,
                        subtitle.removeSuffix(elapsed),
                    ),
                )
            }
        }
        if (expanded && task.detail.isNotBlank()) {
            column.addView(
                TextView(context).apply {
                    text = task.detail
                    textSize = 12f
                    if (task.detail.contains("Arguments") ||
                        task.detail.contains("Result:")
                    ) {
                        typeface = android.graphics.Typeface.MONOSPACE
                    }
                    setTextColor(color(R.color.text_secondary))
                    setTextIsSelectable(true)
                    setLineSpacing(0f, 1.15f)
                    setPadding(0, dp(6), 0, 0)
                },
            )
        }
        row.addView(
            column,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(12); marginEnd = dp(8) },
        )

        val timeText = when {
            task.status == WorkingTaskStatus.RUNNING -> "Now"
            task.sortTimeMs != null ->
                WorkingPanelData.formatClockBn(task.sortTimeMs!!)
            else -> ""
        }
        if (timeText.isNotEmpty()) {
            row.addView(
                TextView(context).apply {
                    text = timeText
                    textSize = 11f
                    setTextColor(color(R.color.text_hint))
                },
            )
        }
        // Per-slice stop (agents M3): slice rows carry
        // "slice-<batchId>/<sliceId>"; Wiring.stopSlice routes the
        // qualified id to only that batch and cancels only it.
        if (task.id.startsWith("slice-") &&
            (task.status == WorkingTaskStatus.RUNNING ||
                task.status == WorkingTaskStatus.QUEUED)
        ) {
            row.addView(
                TextView(context).apply {
                    text = "Stop"
                    textSize = 12f
                    setTextColor(color(R.color.error))
                    // Pass-4 L9: >=48dp touch target inside the
                    // tappable expand row, and one tap only.
                    minWidth = dp(48)
                    minHeight = dp(48)
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(4), dp(4), dp(4))
                    isClickable = true
                    isFocusable = true
                    contentDescription = "Stop " + task.title
                    setOnClickListener {
                        isEnabled = false
                        isClickable = false
                        alpha = 0.5f
                        val stopped = Wiring.stopSlice(
                            task.id.removePrefix("slice-"),
                        )
                        toast(
                            if (stopped) "Stopping…"
                            else "This task is no longer running.",
                        )
                    }
                },
            )
        }
        if (task.detail.isNotBlank()) {
            row.addView(
                TextView(context).apply {
                    text = if (expanded) "▾" else "▸"
                    textSize = 14f
                    setTextColor(color(R.color.text_hint))
                    setPadding(dp(6), 0, 0, 0)
                },
            )
            row.isClickable = true
            row.isFocusable = true
            row.setOnClickListener {
                if (expanded) expandedIds.remove(task.id) else expandedIds.add(task.id)
                renderContent(keepScroll = true)
            }
        }
        row.contentDescription = buildString {
            append(task.title).append(", ").append(task.status.labelBn)
            if (task.subtitle.isNotBlank()) append(", ").append(task.subtitle)
            if (timeText.isNotEmpty()) append(", ").append(timeText)
            if (task.detail.isNotBlank()) {
                append(
                    if (expanded) {
                        ", details expanded"
                    } else {
                        ", tap to see details"
                    },
                )
            }
        }
        return row
    }

    /** Spinner while running, green ✓ done, red ✕ failed, ○ queued. */
    private fun statusIcon(status: WorkingTaskStatus): View {
        val statusColor = color(
            when (status) {
                WorkingTaskStatus.DONE -> R.color.success
                WorkingTaskStatus.FAILED -> R.color.error
                WorkingTaskStatus.RUNNING -> R.color.info
                WorkingTaskStatus.CANCELLED -> R.color.warning
                WorkingTaskStatus.INFO -> R.color.primary
                WorkingTaskStatus.QUEUED -> R.color.text_hint
            },
        )
        val frame = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(withAlpha(statusColor, 0x26))
                setStroke(dp(1), withAlpha(statusColor, 0x66))
            }
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
        }
        if (status == WorkingTaskStatus.RUNNING) {
            frame.addView(
                ProgressBar(context).apply {
                    isIndeterminate = true
                    indeterminateTintList = ColorStateList.valueOf(statusColor)
                },
                FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER),
            )
        } else {
            frame.addView(
                TextView(context).apply {
                    text = when (status) {
                        WorkingTaskStatus.DONE -> "✓"
                        WorkingTaskStatus.FAILED -> "✕"
                        WorkingTaskStatus.CANCELLED -> "⊘"
                        WorkingTaskStatus.INFO -> "i"
                        else -> "○"
                    }
                    textSize = 16f
                    gravity = Gravity.CENTER
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(statusColor)
                },
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        return frame
    }

    // ----------------------------------------------------------- Permissions

    private data class PermissionRow(
        val permission: String,
        val granted: Boolean,
        val runtime: Boolean,
        val noteBn: String?,
    )

    private fun permissionRows(): List<PermissionRow> {
        val pm = context.packageManager
        val requested = runCatching {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
                .requestedPermissions?.toList().orEmpty()
        }.getOrDefault(emptyList())
        val notificationsEnabled = runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE)
                as? NotificationManager
            manager?.areNotificationsEnabled() ?: true
        }.getOrDefault(true)

        return requested
            .filter { it.startsWith("android.permission.") }
            .distinct()
            .map { permission ->
                // POST_NOTIFICATIONS does not exist before API 33:
                // checkSelfPermission reports DENIED there even though
                // no runtime grant is needed, which painted the row
                // red ("Not granted") next to its own "not needed" note.
                val granted = if (
                    permission == "android.permission.POST_NOTIFICATIONS" &&
                    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
                ) {
                    notificationsEnabled
                } else {
                    ContextCompat.checkSelfPermission(context, permission) ==
                        PackageManager.PERMISSION_GRANTED
                }
                val runtime = runCatching {
                    val info = pm.getPermissionInfo(permission, 0)
                    val base = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        info.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE
                    } else {
                        @Suppress("DEPRECATION")
                        info.protectionLevel
                    }
                    base == PermissionInfo.PROTECTION_DANGEROUS
                }.getOrDefault(false)
                val note = when {
                    permission == "android.permission.POST_NOTIFICATIONS" &&
                        granted && !notificationsEnabled ->
                        "Permission granted, but notifications are turned off"
                    permission == "android.permission.POST_NOTIFICATIONS" &&
                        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ->
                        "No separate permission is needed on this phone"
                    else -> null
                }
                PermissionRow(permission, granted, runtime, note)
            }
            .sortedWith(
                compareByDescending<PermissionRow> { it.runtime }
                    .thenBy { WorkingPanelData.permissionLabelBn(it.permission).titleBn },
            )
    }

    private fun renderPermissions() {
        val rows = permissionRows()
        val grantedCount = rows.count { it.granted }
        contentColumn.addView(
            infoCard(
                icon = "🛡",
                title = WorkingPanelData.bnNumber(grantedCount) +
                    " of " + countLabel(rows.size, "permission") + " granted",
                body = "Permissions you can grant or turn off yourself " +
                    "are shown first. Tap any row to open app settings.",
            ),
        )
        if (rows.isEmpty()) {
            contentColumn.addView(
                emptyState(
                    icon = "🛡",
                    title = "No permission information found",
                    body = "The app's permission list could not be read.",
                ),
            )
            return
        }
        for (row in rows) {
            val label = WorkingPanelData.permissionLabelBn(row.permission)
            val view = cardRow()
            view.addView(
                statusIcon(
                    if (row.granted) WorkingTaskStatus.DONE else WorkingTaskStatus.FAILED,
                ),
            )
            val column = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }
            column.addView(
                TextView(context).apply {
                    text = label.titleBn
                    textSize = 14f
                    setTextColor(color(R.color.text_primary))
                },
            )
            column.addView(
                TextView(context).apply {
                    text = row.noteBn ?: label.purposeBn
                    textSize = 12f
                    setTextColor(
                        color(
                            if (row.noteBn != null) R.color.warning
                            else R.color.text_secondary
                        ),
                    )
                    setPadding(0, dp(2), 0, 0)
                },
            )
            view.addView(
                column,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginStart = dp(12); marginEnd = dp(8) },
            )
            view.addView(
                chip(
                    text = when {
                        row.granted && row.runtime -> "Granted"
                        row.granted -> "Granted at install"
                        else -> "Not granted"
                    },
                    textColorRes = if (row.granted) R.color.success else R.color.error,
                ),
            )
            view.isClickable = true
            view.isFocusable = true
            view.contentDescription =
                "${label.titleBn}: " +
                    "${if (row.granted) "Granted" else "Not granted"}. " +
                    "Tap to open settings"
            view.setOnClickListener { openAppSettings() }
            contentColumn.addView(view)
        }
        contentColumn.addView(
            actionButton("Open app settings", filled = false) { openAppSettings() },
        )
    }

    private fun openAppSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        )
        runCatching { activity.startActivity(intent) }
            .onFailure { toast("Could not open settings") }
    }

    // --------------------------------------------------------------- Browser

    private fun renderBrowser() {
        val state = runCatching { hooks.browserState() }.getOrNull()
        if (state == null) {
            contentColumn.addView(
                emptyState(
                    icon = "🖥",
                    title = "Browser not opened yet",
                    body = "When you open the browser tab, you will see " +
                        "here which page is open and who is controlling " +
                        "it — you or the assistant.",
                ),
            )
        } else {
            val rawUrl = state.url?.takeIf { it.isNotBlank() && it != "about:blank" }
            // Host+path only: query/fragment can carry tokens and are
            // shoulder-surf/screenshot visible in this panel.
            val url = rawUrl?.let { value ->
                runCatching {
                    val uri = Uri.parse(value)
                    val host = uri.host
                    if (host.isNullOrBlank()) {
                        value.substringBefore('?').substringBefore('#')
                    } else {
                        host + (uri.path ?: "")
                    }
                }.getOrDefault(
                    value.substringBefore('?').substringBefore('#'),
                )
            }
            contentColumn.addView(
                infoCard(
                    icon = "🖥",
                    // Pass-5 L6: cap page-controlled title/URL.
                    title = state.title?.takeIf { it.isNotBlank() }
                        ?.let { ActivityStep.capText(it, MAX_TITLE_CHARS) }
                        ?: if (url != null) "Page open" else "No page open",
                    body = url?.let {
                        ActivityStep.capText(it, MAX_SUBTITLE_CHARS)
                    } ?: "No website has been opened yet.",
                ),
            )
            contentColumn.addView(
                infoRow(
                    "Who is controlling",
                    if (state.paused) {
                        "You — the assistant's browser actions are paused"
                    } else {
                        "The assistant can control it"
                    },
                ),
            )
            contentColumn.addView(
                infoRow(
                    "Back / forward",
                    "${if (state.canGoBack) "Can go back" else "Cannot go back"} • " +
                        if (state.canGoForward) "Can go forward" else "Cannot go forward",
                ),
            )
            contentColumn.addView(
                infoRow(
                    "Browser actions",
                    "Used " +
                        WorkingPanelData.bnNumber(state.actionsUsed.coerceAtLeast(0)) +
                        ", " +
                        WorkingPanelData.bnNumber(
                            state.actionsRemaining.coerceAtLeast(0),
                        ) + " remaining",
                ),
            )
        }

        val cookies = cookieStatus
        contentColumn.addView(sectionHeader("Saved logins (cookies)"))
        when {
            !dataLoaded -> contentColumn.addView(
                infoRow("Status", "Loading…"),
            )
            cookies == null || cookies.count == 0 -> contentColumn.addView(
                infoRow(
                    "Status",
                    "No logins saved — cookies can be imported from " +
                        "the browser tab",
                ),
            )
            else -> {
                contentColumn.addView(
                    infoRow(
                        "Saved cookies",
                        countLabel(cookies.count, "cookie") + ", from " +
                            countLabel(cookies.domains.size, "site"),
                    ),
                )
                if (cookies.domains.isNotEmpty()) {
                    contentColumn.addView(
                        infoRow(
                            "Sites",
                            ActivityStep.capText(
                                cookies.domains.take(MAX_COOKIE_DOMAINS)
                                    .joinToString(", "),
                                MAX_SUBTITLE_CHARS,
                            ) +
                                if (cookies.domains.size > MAX_COOKIE_DOMAINS) {
                                    " …and " + WorkingPanelData.bnNumber(
                                        cookies.domains.size - MAX_COOKIE_DOMAINS,
                                    ) + " more"
                                } else {
                                    ""
                                },
                        ),
                    )
                }
                cookies.earliestExpiryEpochSec?.let { expirySec ->
                    val nowMs = System.currentTimeMillis()
                    val expiryMs = expirySec * 1_000L
                    contentColumn.addView(
                        infoRow(
                            "Earliest expiry",
                            if (expiryMs > nowMs) {
                                WorkingPanelData.formatDateBn(expiryMs, nowMs)
                            } else {
                                "Already expired"
                            },
                        ),
                    )
                }
                contentColumn.addView(
                    noteText("Cookie values are never shown here — only counts and site names."),
                )
            }
        }

        hooks.onOpenBrowserTab?.let { open ->
            contentColumn.addView(
                actionButton("Go to browser tab", filled = true) {
                    dismissSheet()
                    open()
                },
            )
        }
    }

    // --------------------------------------------------------------- History

    private fun renderHistory() {
        if (sessions.isEmpty()) {
            contentColumn.addView(
                emptyState(
                    icon = "○",
                    title = if (dataLoaded) "No chats yet" else "Loading…",
                    body = if (dataLoaded) {
                        "When you start a new chat, all your previous " +
                            "chats will be available here."
                    } else {
                        "Loading chat history…"
                    },
                ),
            )
            return
        }
        val now = System.currentTimeMillis()
        val currentId = hooks.currentSessionId().ifBlank {
            Prefs.get(context).activeSessionId
        }
        val grouped = sessions.groupBy {
            WorkingPanelData.dayGroupOf(it.updatedAtMs, now)
        }
        var budget = MAX_HISTORY_ROWS
        for (group in WorkingDayGroup.entries) {
            val rows = grouped[group] ?: continue
            if (rows.isEmpty() || budget <= 0) continue
            contentColumn.addView(
                sectionHeader(
                    group.labelBn + " • " + countLabel(rows.size, "chat"),
                ),
            )
            for (session in rows.take(budget)) {
                contentColumn.addView(sessionRow(session, currentId, now))
                budget--
            }
        }
        if (sessions.size > MAX_HISTORY_ROWS) {
            contentColumn.addView(
                noteText(
                    "+ " + countLabel(
                        sessions.size - MAX_HISTORY_ROWS, "more chat",
                    ) + " — showing the newest ones.",
                ),
            )
        }
    }

    private fun sessionRow(session: Session, currentId: String, nowMs: Long): View {
        val row = cardRow()
        row.addView(
            statusIcon(
                when {
                    session.isRunning -> WorkingTaskStatus.RUNNING
                    session.id == currentId -> WorkingTaskStatus.INFO
                    else -> WorkingTaskStatus.QUEUED
                },
            ),
        )
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        column.addView(
            TextView(context).apply {
                text = session.title.takeIf { it.isNotBlank() }
                    ?.let { ActivityStep.capText(it, MAX_TITLE_CHARS) }
                    ?: "New chat"
                textSize = 14f
                setTextColor(
                    color(
                        if (session.id == currentId) R.color.primary
                        else R.color.text_primary
                    ),
                )
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            },
        )
        val subtitle = buildString {
            append(modeLabelBn(session.mode))
            if (session.messageCount > 0) {
                append(" • ")
                append(countLabel(session.messageCount, "message"))
            }
            if (session.isRunning) append(" • Task running")
            else if (session.id == currentId) append(" • Open now")
            if (session.lastMessagePreview.isNotBlank()) {
                append("\n")
                // Pass-5 L6: preview is message-controlled text.
                append(
                    ActivityStep.capText(
                        session.lastMessagePreview, MAX_SUBTITLE_CHARS,
                    ),
                )
            }
        }
        column.addView(
            TextView(context).apply {
                text = subtitle
                textSize = 12f
                setTextColor(color(R.color.text_secondary))
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            },
        )
        row.addView(
            column,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(12); marginEnd = dp(8) },
        )
        row.addView(
            TextView(context).apply {
                text = WorkingPanelData.relativeBn(session.updatedAtMs, nowMs)
                textSize = 11f
                setTextColor(color(R.color.text_hint))
            },
        )
        row.isClickable = true
        row.isFocusable = true
        row.contentDescription =
            ActivityStep.capText(
                session.title.ifBlank { "New chat" }, MAX_TITLE_CHARS,
            ) + ", " +
                WorkingPanelData.relativeBn(session.updatedAtMs, nowMs)
        row.setOnClickListener {
            val hook = hooks.onSessionClick
            if (hook != null) {
                dismissSheet()
                hook(session.id)
            } else {
                toast("Opening chats is not connected in this panel yet")
            }
        }
        return row
    }

    /** a•••@example.com — full email need not sit on screen. */
    private fun maskEmail(email: String): String {
        val at = email.indexOf('@')
        if (at <= 0) return email
        return email.first() + "•••" + email.substring(at)
    }

    private fun modeLabelBn(mode: AgentMode): String = when (mode) {
        AgentMode.CODER -> "Web builder"
        AgentMode.GENERAL -> "General assistant"
        AgentMode.IMAGE -> "Image creation"
        AgentMode.SEARCH -> "Web search"
    }

    // -------------------------------------------------------------- Identity

    private fun renderIdentity() {
        val name = AvatarStore.assistantDisplayName(context)
        val hasCustom = runCatching { AvatarStore.hasCustomAvatar(context) }
            .getOrDefault(false)
        contentColumn.addView(
            infoCard(
                icon = "◉",
                title = name,
                body = if (hasCustom) {
                    val updated = AvatarStore.lastUpdatedAtMs(context)
                    "Using your chosen picture" +
                        if (updated > 0L) {
                            " • Changed " + WorkingPanelData.relativeBn(
                                updated, System.currentTimeMillis(),
                            )
                        } else {
                            ""
                        }
                } else {
                    "Using the default picture — made from the first letter of the name"
                },
            ),
        )
        contentColumn.addView(
            actionButton("Change avatar", filled = false) { onEditAvatar() },
        )
        contentColumn.addView(
            actionButton("Change assistant name", filled = false) {
                showRenameDialog()
            },
        )

        contentColumn.addView(sectionHeader("Sign-in"))
        val authState = runCatching { WorkingPanel.auth(context).state.value }
            .getOrNull()
        val prefs = Prefs.get(context)
        when (authState) {
            is AuthState.SignedIn -> {
                val user = authState.user
                contentColumn.addView(
                    infoRow(
                        "Status",
                        "Signed in" +
                            (user.displayName?.takeIf { it.isNotBlank() }
                                ?.let { " — $it" } ?: ""),
                    ),
                )
                user.email?.takeIf { it.isNotBlank() }?.let { email ->
                    contentColumn.addView(infoRow("Email", maskEmail(email)))
                }
                hooks.onSignOutClick?.let { signOut ->
                    contentColumn.addView(
                        actionButton("Sign out", filled = false) { signOut() },
                    )
                }
            }
            is AuthState.SignedOut -> {
                contentColumn.addView(infoRow("Status", "Not signed in"))
                if (prefs.isSignedIn) {
                    contentColumn.addView(
                        infoRow(
                            "Saved account",
                            prefs.accountDisplayName.ifBlank {
                                maskEmail(prefs.accountEmail)
                            },
                        ),
                    )
                }
                val signIn = hooks.onSignInClick
                if (signIn != null) {
                    contentColumn.addView(
                        actionButton("Sign in", filled = true) { signIn() },
                    )
                } else {
                    contentColumn.addView(
                        noteText(
                            "Sign-in is not connected from this panel " +
                                "yet. The app will still work without " +
                                "signing in, using your own keys and " +
                                "free models.",
                        ),
                    )
                }
            }
            is AuthState.NotConfigured -> {
                contentColumn.addView(
                    infoRow(
                        "Status",
                        "Google sign-in is not set up in this build",
                    ),
                )
                contentColumn.addView(
                    noteText(
                        "The app will still work without signing in — " +
                            "you can use your own keys and free models.",
                    ),
                )
            }
            null -> contentColumn.addView(
                infoRow("Status", "Could not read sign-in status"),
            )
        }

        contentColumn.addView(sectionHeader("App"))
        val version = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull()
        contentColumn.addView(
            infoRow(
                "Version",
                version?.let { WorkingPanelData.bnDigits(it) } ?: "Unknown",
            ),
        )
        contentColumn.addView(
            infoRow(
                "Notification permission",
                if (NotificationPermission.isGranted(context)) {
                    "Granted"
                } else {
                    "Not granted"
                },
            ),
        )
    }

    // ------------------------------------------------------------ row helpers

    private fun cardRow(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14).toFloat()
            setColor(color(R.color.surface_container_low))
            setStroke(dp(1), color(R.color.outline_variant))
        }
        setPadding(dp(14), dp(12), dp(14), dp(12))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(8) }
    }

    private fun sectionHeader(text: String): TextView = TextView(context).apply {
        this.text = text
        textSize = 13f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(color(R.color.text_secondary))
        setPadding(0, dp(10), 0, dp(8))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
    }

    private fun infoCard(icon: String, title: String, body: String): View {
        val row = cardRow()
        row.addView(
            TextView(context).apply {
                text = icon
                textSize = 20f
                gravity = Gravity.CENTER
                setTextColor(color(R.color.primary))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(withAlpha(color(R.color.primary), 0x26))
                }
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            },
        )
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        column.addView(
            TextView(context).apply {
                text = title
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(color(R.color.text_primary))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            },
        )
        column.addView(
            TextView(context).apply {
                text = body
                textSize = 12f
                setTextColor(color(R.color.text_secondary))
                setPadding(0, dp(2), 0, 0)
            },
        )
        row.addView(
            column,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(12) },
        )
        return row
    }

    private fun infoRow(label: String, value: String): View {
        val row = cardRow()
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        column.addView(
            TextView(context).apply {
                text = label
                textSize = 12f
                setTextColor(color(R.color.text_hint))
            },
        )
        column.addView(
            TextView(context).apply {
                text = value
                textSize = 14f
                setTextColor(color(R.color.text_primary))
                setPadding(0, dp(2), 0, 0)
            },
        )
        row.addView(
            column,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        return row
    }

    private fun emptyState(icon: String, title: String, body: String): View {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(36), dp(24), dp(24))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        column.addView(
            TextView(context).apply {
                text = icon
                textSize = 34f
                gravity = Gravity.CENTER
                setTextColor(color(R.color.text_hint))
            },
        )
        column.addView(
            TextView(context).apply {
                text = title
                textSize = 15f
                gravity = Gravity.CENTER
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(color(R.color.text_primary))
                setPadding(0, dp(10), 0, 0)
            },
        )
        column.addView(
            TextView(context).apply {
                text = body
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(color(R.color.text_secondary))
                setPadding(0, dp(6), 0, 0)
            },
        )
        return column
    }

    private fun noteText(text: String): TextView = TextView(context).apply {
        this.text = text
        textSize = 12f
        setTextColor(color(R.color.text_hint))
        setPadding(dp(4), dp(2), dp(4), dp(10))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
    }

    private fun chip(text: String, textColorRes: Int): TextView =
        TextView(context).apply {
            this.text = text
            textSize = 11f
            gravity = Gravity.CENTER
            setTextColor(color(textColorRes))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(withAlpha(color(textColorRes), 0x26))
            }
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }

    private fun actionButton(
        text: String,
        filled: Boolean,
        onClick: () -> Unit,
    ): MaterialButton = MaterialButton(context).apply {
        this.text = text
        textSize = 14f
        isAllCaps = false
        cornerRadius = dp(14)
        if (filled) {
            backgroundTintList = ColorStateList.valueOf(color(R.color.primary))
            setTextColor(color(R.color.on_primary))
        } else {
            backgroundTintList =
                ColorStateList.valueOf(color(R.color.surface_container_low))
            strokeWidth = dp(1)
            strokeColor = ColorStateList.valueOf(color(R.color.outline_variant))
            setTextColor(color(R.color.text_primary))
        }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(48),
        ).apply { topMargin = dp(6); bottomMargin = dp(6) }
        setOnClickListener { onClick() }
    }

    // ------------------------------------------------------------------ misc

    private fun dismissSheet() {
        onCloseRequest?.invoke()
    }

    /** "1 task" / "3 tasks" with English digits. */
    private fun countLabel(count: Int, singular: String): String =
        WorkingPanelData.bnNumber(count) + " " +
            if (count == 1) singular else singular + "s"

    private fun toast(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    private fun color(resId: Int): Int = ContextCompat.getColor(context, resId)

    private fun dp(value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    private fun rounded(fillColor: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fillColor)
        }

    private fun withAlpha(color: Int, alpha: Int): Int =
        (alpha shl 24) or (color and 0x00FFFFFF)

    private companion object {
        // Default rendered rows (pass-4 M4: 80 full cards rebuilt
        // 4x/s starved the A07); "show more" raises the limit.
        const val MAX_TASKS = 30
        const val SHOW_MORE_STEP = 50
        const val ACTIVITY_RENDER_MS = 1_000L
        const val MAX_SUBTITLE_CHARS = 300
        const val MAX_TITLE_CHARS = 200
        const val MAX_DETAIL_CHARS = 2_000
        const val MAX_HISTORY_ROWS = 50
        const val MAX_TOOL_TASKS = 50
        const val MAX_COOKIE_DOMAINS = 8
        const val DETAIL_MIN_CHARS = 90
        const val MAX_NAME_CHARS = 40
        const val RENDER_THROTTLE_MS = 250L
    }
}

/**
 * Slice-row subtitle (pass-5 M3): the trains-on-prompts disclosure
 * comes FIRST, before role/tool/free-text detail, so neither the
 * char cap nor the 2-line ellipsise can truncate it away — the
 * slices with the longest detail are exactly the ones doing real
 * work on a trains lane. Pure; unit-tested.
 */
internal fun buildSliceSubtitleBn(
    agentLabel: String?,
    toolLabel: String?,
    detail: String,
    trainsOnPrompts: Boolean,
    maxChars: Int,
): String = ActivityStep.capText(
    listOfNotNull(
        if (trainsOnPrompts) ActivityStep.TRAINS_LABEL_BN else null,
        agentLabel?.takeIf { it.isNotBlank() },
        toolLabel?.takeIf { it.isNotBlank() },
        detail.takeIf { it.isNotBlank() }
            ?.let { ActivityStep.capText(it, maxChars) },
    ).joinToString(" • "),
    maxChars,
)

/**
 * Qualified ids of the sub-tasks stop-all will stop (pass-5 M6):
 * running/queued slice rows only, snapshot at render/dialog time
 * so confirm stops exactly what was counted. Pure; unit-tested.
 */
internal fun stoppableSliceIds(tasks: List<WorkingTask>): List<String> =
    tasks.filter {
        it.id.startsWith("slice-") &&
            (it.status == WorkingTaskStatus.RUNNING ||
                it.status == WorkingTaskStatus.QUEUED)
    }.map { it.id.removePrefix("slice-") }
