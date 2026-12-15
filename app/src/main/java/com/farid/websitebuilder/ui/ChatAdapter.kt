package com.farid.websitebuilder.ui

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Looper
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.Chronometer
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.farid.websitebuilder.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** চ্যাটের একেকটি আইটেম: বার্তা, টুল ধাপের কার্ড, অথবা thinking সারি। */
sealed class ChatItem {
    abstract val id: String

    enum class Role { USER, ASSISTANT, SYSTEM, ERROR }

    data class Message(
        override val id: String,
        val role: Role,
        val text: String,
        val options: List<String> = emptyList(),
        val timestampMs: Long = System.currentTimeMillis(),
        /** Turn ran on a free lane that may train on prompts: show the
         *  honest label chip inside this bubble. */
        val trainsOnPrompts: Boolean = false,
        /** Pre-turn project checkpoint id that restores before this turn's edits. */
        val checkpointId: String? = null,
    ) : ChatItem()

    enum class ToolStatus { RUNNING, DONE, FAILED, INFO }

    /**
     * One tool call card. [title] is the one-line summary; the
     * expandable sections come from [argumentsSummary] /
     * [resultSummary] / [errorSummary] (already redacted + capped by
     * the engine/bridge — the row scrubs obvious secret shapes again
     * at bind). [detail] is the legacy single-string channel and is
     * shown as the Detail/Error section when the richer fields are
     * absent. [cancelled] is separate from [status] so existing
     * exhaustive `when (status)` callers keep compiling; a cancelled
     * step renders ⊘ Cancelled, never ✓ Done (audit A4).
     */
    data class ToolStep(
        override val id: String,
        val title: String,
        val detail: String = "",
        val status: ToolStatus = ToolStatus.RUNNING,
        /** Raw tool name, e.g. `write_file`; shown under the title. */
        val toolName: String = "",
        val argumentsSummary: String = "",
        val resultSummary: String = "",
        val errorSummary: String = "",
        val startedAtMs: Long? = null,
        val finishedAtMs: Long? = null,
        val cancelled: Boolean = false,
        /** "Main agent" or the subagent role that ran the tool. */
        val agentLabel: String = "",
        val trainsOnPrompts: Boolean = false,
        val diffSummary: String = "",
    ) : ChatItem() {
        val hasExpandable: Boolean
            get() = detail.isNotBlank() || argumentsSummary.isNotBlank() ||
                diffSummary.isNotBlank() || resultSummary.isNotBlank() ||
                errorSummary.isNotBlank()

        fun elapsedMs(nowMs: Long): Long? {
            val start = startedAtMs ?: return null
            return ((finishedAtMs ?: nowMs) - start).coerceAtLeast(0L)
        }
    }

    /** Phase shown on the in-chat thinking row. */
    enum class ThinkingPhase(val label: String) {
        WAITING("Waiting…"),
        THINKING("Thinking…"),
        STREAMING("Writing…"),
        WORKING("Working…"),
    }

    /**
     * In-chat "avatar + is working" row for one turn/round: spinner,
     * phase label, model label and a ticking elapsed timer while
     * running; "Thought for 0:12" once finished. [summary] is the
     * provider's thinking summary/reasoning text where the provider
     * actually emits one (cumulative snapshot, not a delta — see
     * [ChatAdapter.appendThinkingSummary] for delta streams); blank
     * means the provider gave none and nothing is invented.
     */
    data class Thinking(
        override val id: String,
        val label: String = "Thinking…",
        val summary: String = "",
        val modelLabel: String = "",
        val phase: ThinkingPhase = ThinkingPhase.THINKING,
        val startedAtMs: Long? = System.currentTimeMillis(),
        val finishedAtMs: Long? = null,
        val failed: Boolean = false,
        val cancelled: Boolean = false,
        val errorSummary: String = "",
        val agentLabel: String = "",
        val trainsOnPrompts: Boolean = false,
    ) : ChatItem() {
        val isRunning: Boolean
            get() = finishedAtMs == null && !failed && !cancelled

        val hasExpandable: Boolean
            get() = summary.isNotBlank() || errorSummary.isNotBlank()

        fun elapsedMs(nowMs: Long): Long? {
            val start = startedAtMs ?: return null
            return ((finishedAtMs ?: nowMs) - start).coerceAtLeast(0L)
        }
    }
}

/**
 * Which chat items render in the transcript. Tool steps and
 * thinking rows are work activity: by default they render in
 * chat as ONE grouped "Action history" card per contiguous run
 * (see [ActionHistory.project]) — never as individual rows —
 * and the full detail also stays in the working panel
 * (assistant avatar / header tap). Turning the flag off hides
 * activity from chat entirely (panel only). Messages — user,
 * assistant, system, error — always render. Pure, so the
 * policy is unit-testable without Android views.
 */
object ChatActivityVisibility {
    /** Default: grouped Action history cards in the transcript. */
    const val SHOW_TOOL_ACTIVITY_IN_CHAT_DEFAULT: Boolean = true

    fun isVisibleInChat(
        item: ChatItem,
        showToolActivityInChat: Boolean =
            SHOW_TOOL_ACTIVITY_IN_CHAT_DEFAULT,
    ): Boolean = when (item) {
        is ChatItem.Message -> true
        is ChatItem.ToolStep, is ChatItem.Thinking ->
            showToolActivityInChat
    }

    fun visibleItems(
        items: List<ChatItem>,
        showToolActivityInChat: Boolean =
            SHOW_TOOL_ACTIVITY_IN_CHAT_DEFAULT,
    ): List<ChatItem> = items.filter {
        isVisibleInChat(it, showToolActivityInChat)
    }
}

/**
 * চ্যাট তালিকার অ্যাডাপ্টার: বার্তার বাবল (ব্যবহারকারী ডানে, সহকারী বামে),
 * আর প্রশ্নের অপশন বোতাম।
 * অপশনে ট্যাপ করলে [onOption] দিয়ে সেই লেখাটাই উত্তর হিসেবে যায়।
 *
 * Tool activity renders in the transcript as grouped
 * "Action history" cards ([ChatActivityVisibility] +
 * [ActionHistory.project]): each contiguous run of
 * [ChatItem.ToolStep] / [ChatItem.Thinking] items is ONE card
 * (header + Show/Hide details + per-step command/thought rows),
 * never one row per step. The full store still feeds the
 * working panel via [toolSteps] / [thinkingSteps] / [snapshot],
 * and tapping the assistant avatar/header ([onAvatarClick])
 * still opens that panel. Setting [showToolActivityInChat]
 * false hides the cards again (panel only).
 * Host wiring: [setAssistantState] on working changes,
 * [showWorking]/[updateWorking]/[hideWorking] (or [upsertThinking]
 * with explicit ids) on turn events, [onAvatarClick] to open the
 * panel. Existing submit/add/upsertToolStep callers keep working
 * unchanged — submit interleaves stamped activity into the
 * transcript by timestamp (reload/switch tail-appends group per
 * turn, not as one merged card at the bottom).
 */
class ChatAdapter(
    /** Option text + the session the adapter was bound to when the
     *  option was rendered: a tap during the post-switch load
     *  window must not send the previous chat's answer into the
     *  newly opened chat. */
    private val onOption: (String, String) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    /** Session whose items were last SUBMITTED; set by the host
     *  only on submit, never on append (H2). Per-item session ids
     *  below are the actual option-binding authority. */
    @Volatile
    var boundSessionId: String = ""
        set(value) {
            if (field == value) return
            val switching = field.isNotBlank() && value.isNotBlank()
            field = value
            if (switching) {
                // Show/Hide choices belong to the chat they were
                // made in: step ids repeat across chats (call_1,
                // working rows), so carrying overrides over a
                // switch expanded/collapsed the new chat's cards
                // by another chat's choices.
                actionHistoryOverrides.clear()
            }
        }

    private val items = mutableListOf<ChatItem>()
    /** Session each item belongs to, parallel to [items]: an option
     *  captures its OWN item's session at bind, so a rebind during
     *  the post-switch load window cannot rebind the previous
     *  chat's question to the new chat (H2). */
    private val itemSessionIds = mutableListOf<String>()
    /** Keys ("m:"/"t:" + id) currently in [items], for O(1) add. */
    private val itemKeys = mutableSetOf<String>()
    /** Old rows while a submit dispatch runs (stable-id queries
     *  for removed positions resolve against them, L4). */
    private var dispatchOldRows: List<ActionHistoryRow>? = null

    /** Cached transcript projection; invalidated on every store
     *  mutation so binds never re-group/re-scrub the whole store. */
    private var cachedRows: List<ActionHistoryRow>? = null

    /**
     * Step mapping cached per store-item INSTANCE (identity, not
     * equality — hashing/comparing long argument strings per
     * lookup would defeat it). An upsert replaces the instance,
     * so only the changed step is re-scrubbed; without this,
     * every streaming thinking delta re-scrubbed all history.
     */
    private val stepCache =
        java.util.IdentityHashMap<ChatItem, ActionHistoryStep>()

    private fun cachedStepOf(item: ChatItem): ActionHistoryStep =
        stepCache.getOrPut(item) { ActionHistory.stepOf(item) }

    /** Assistant display name for bubble/thinking headers. */
    var assistantName: String = ""
        private set

    /** True while a turn runs for the bound chat (working chip/dot). */
    var isWorking: Boolean = false
        private set

    /** Exact working text from the host; blank = "Working…". */
    var workingLabel: String = ""
        private set

    /** Avatar/header tap in chat (host opens the is-working panel). */
    var onAvatarClick: (() -> Unit)? = null

    /** Tap handler for the per-turn 1-tap Restore checkpoint button. */
    var onUndoCheckpoint: ((String) -> Unit)? = null

    /**
     * Render grouped Action history cards in the transcript.
     * Default true (site parity); false hides activity from chat
     * entirely, leaving it in the working panel only. Setting it
     * re-renders the whole visible projection.
     */
    var showToolActivityInChat: Boolean =
        ChatActivityVisibility.SHOW_TOOL_ACTIVITY_IN_CHAT_DEFAULT
        set(value) {
            if (field == value) return
            field = value
            assertMainThread()
            recomputeLastMessageIndex()
            // The full rebind below repaints the working chip;
            // resync flip detection or the next activity change
            // compares against a stale running-ness and the chip
            // is left showing the old state.
            lastHasRunningActivity = hasRunningActivity()
            notifyDataSetChanged()
        }

    /** True when [item] renders in chat under the current policy. */
    private fun isVisibleInChat(item: ChatItem): Boolean =
        ChatActivityVisibility.isVisibleInChat(
            item, showToolActivityInChat,
        )

    /** Store items that contribute to the transcript, in order. */
    private fun visibleItemsLocked(): List<ChatItem> =
        items.filter { isVisibleInChat(it) }

    /**
     * The rendered rows: message bubbles + one Action history
     * card per contiguous activity run. Cached; every store
     * mutation invalidates via [recomputeLastMessageIndex].
     */
    private fun visibleRows(): List<ActionHistoryRow> =
        synchronized(items) {
            cachedRows ?: ActionHistory.project(
                items, showToolActivityInChat, ::cachedStepOf,
            ).also { rows ->
                cachedRows = rows
                // Bound the step cache to roughly the live store:
                // replaced/removed instances must not accumulate.
                if (stepCache.size > items.size * 2 + 64) {
                    val live = java.util.Collections.newSetFromMap(
                        java.util.IdentityHashMap<ChatItem, Boolean>(),
                    )
                    live.addAll(items)
                    stepCache.keys.retainAll(live)
                }
            }
        }

    private fun invalidateRows() {
        synchronized(items) { cachedRows = null }
    }

    /**
     * Transcript row index of the store item at [storeIndex]:
     * a message is its own row; an activity item is its run's
     * card row. -1 when the item does not render (activity
     * hidden, or a bad index).
     */
    private fun rowIndexOfStore(storeIndex: Int): Int {
        if (storeIndex < 0) return -1
        var row = -1
        var inRun = false
        for (index in 0..storeIndex) {
            val item = items.getOrNull(index) ?: return -1
            when {
                item is ChatItem.Message -> {
                    row++
                    inRun = false
                }
                showToolActivityInChat && !inRun -> {
                    row++
                    inRun = true
                }
            }
            if (index == storeIndex) {
                return if (item is ChatItem.Message ||
                    showToolActivityInChat
                ) {
                    row
                } else {
                    -1
                }
            }
        }
        return -1
    }

    /** Group id of the activity run containing [storeIndex]. */
    private fun groupIdAtStoreIndex(storeIndex: Int): String? {
        if (!ActionHistory.isActivity(
                items.getOrNull(storeIndex) ?: return null,
            )
        ) {
            return null
        }
        var start = storeIndex
        while (start > 0 &&
            ActionHistory.isActivity(items[start - 1])
        ) {
            start--
        }
        return "action-history:" + ActionHistory.stepKey(items[start])
    }

    /** Running-ness last notified to the working chip row. */
    private var lastHasRunningActivity: Boolean = false

    /**
     * Activity changed. Hidden mode: the only in-chat trace is
     * the working chip on the latest bubble, so rebind that row
     * every time. Grouped mode: the card itself was already
     * notified by the caller; only rebind the chip row when
     * running-ness actually flips, so per-step updates do not
     * rebuild the bubble (and its option buttons) each time.
     */
    private fun notifyAfterActivityChange() {
        if (!showToolActivityInChat) {
            val index = lastMessageIndex
            if (index >= 0) notifyItemChanged(index)
            return
        }
        val running = hasRunningActivity()
        if (running == lastHasRunningActivity) return
        lastHasRunningActivity = running
        val index = lastMessageIndex
        if (index >= 0) notifyItemChanged(index)
    }

    /** Bumped by [refreshAvatars] so holders reload the photo. */
    private var avatarGeneration: Int = 0

    /**
     * User Show/Hide overrides per Action history card id;
     * survives rebind/recycle and step appends to the same run.
     * Absent = default (expanded while running, then collapsed).
     */
    private val actionHistoryOverrides = mutableMapOf<String, Boolean>()

    /** Session of the last [submit]; a submit for another chat
     *  clears [actionHistoryOverrides] even when the host set
     *  [boundSessionId] before submitting (the setter alone
     *  cannot see that switch). */
    private var lastSubmittedSessionId: String = ""

    /**
     * Header identity + working state. Rebinds only assistant-side
     * rows (bubbles/thinking/tools), never user bubbles.
     */
    fun setAssistantState(
        name: String,
        working: Boolean,
        label: String = "",
    ) {
        assertMainThread()
        if (assistantName == name && isWorking == working &&
            workingLabel == label
        ) {
            // Identity state is unchanged, but the chip also
            // derives from running activity in the store, which a
            // submit may have replaced underneath us: rebind the
            // chip row if that flipped, or it stays stale.
            val running = hasRunningActivity()
            if (running != lastHasRunningActivity) {
                lastHasRunningActivity = running
                val index = lastMessageIndex
                if (index >= 0) notifyItemChanged(index)
            }
            return
        }
        assistantName = name
        isWorking = working
        workingLabel = label
        lastHasRunningActivity = hasRunningActivity()
        // Assistant-side bubbles only: Action history cards do
        // not carry the avatar/name, and user bubbles never
        // change with assistant state.
        val changed = visibleRows().mapIndexedNotNull { index, row ->
            index.takeIf {
                row is ActionHistoryRow.Message &&
                    (row.item.role == ChatItem.Role.ASSISTANT ||
                        row.item.role == ChatItem.Role.ERROR)
            }
        }
        changed.forEach { notifyItemChanged(it) }
    }

    /**
     * True when any tool/thinking row is running. Lets the working
     * chip/dot stay truthful even before the host wires
     * [setAssistantState] (existing tool events alone drive it).
     */
    private fun hasRunningActivity(): Boolean = synchronized(items) {
        anyRunningActivity(items)
    }

    private fun anyRunningActivity(list: List<ChatItem>): Boolean =
        list.any { item ->
            (item is ChatItem.ToolStep &&
                item.status == ChatItem.ToolStatus.RUNNING &&
                !item.cancelled) ||
                (item is ChatItem.Thinking && item.isRunning)
        }

    /** Reload avatar photos in visible rows (picker changed it). */
    fun refreshAvatars() {
        assertMainThread()
        avatarGeneration++
        val count = visibleRows().size
        if (count > 0) notifyItemRangeChanged(0, count)
    }

    private fun keyOf(item: ChatItem): String =
        ActionHistory.stepKey(item)

    /** Session of the transcript row at [position] (adapter index):
     *  a card row takes the session of its run's first step. */
    fun sessionIdAt(position: Int): String {
        val row = visibleRows().getOrNull(position)
            ?: return boundSessionId
        val key = when (row) {
            is ActionHistoryRow.Message -> keyOf(row.item)
            is ActionHistoryRow.Group ->
                row.group.steps.firstOrNull()?.id
        } ?: return boundSessionId
        return synchronized(items) {
            val index = items.indexOfFirst { keyOf(it) == key }
            itemSessionIds.getOrNull(index) ?: boundSessionId
        }
    }

    /** Sequential stable ids: String.hashCode() is 32-bit and collides
     *  across message/tool-step ids, breaking stable-id assumptions. */
    private val stableIds = mutableMapOf<String, Long>()
    private var nextStableId = 1L

    /** Transcript-row index of the newest Message (an Action
     *  history card after it does not close its option
     *  question), or -1. Maintained on every mutation so bind
     *  never reads bindingAdapterPosition (NO_POSITION in
     *  pre-layout binds briefly disabled the live question). */
    private var lastMessageIndex = -1

    /**
     * Invalidate the row cache and recompute [lastMessageIndex].
     * Every store mutation funnels through here before it
     * notifies, so the projection can never go stale.
     */
    private fun recomputeLastMessageIndex() {
        invalidateRows()
        lastMessageIndex = visibleRows()
            .indexOfLast { it is ActionHistoryRow.Message }
    }

    private fun stableIdForKey(key: String): Long =
        stableIds.getOrPut(key) { nextStableId++ }

    /** Rounded backgrounds cached per (colour, radius): binds must not
     *  allocate a fresh drawable for every bubble/chip/button. The
     *  adapter dies with the activity, so a theme recreate rebuilds it. */
    private val drawableCache = mutableMapOf<Pair<Int, Float>, GradientDrawable>()

    /** True when nothing renders in chat (no bubbles, no cards). */
    val isEmpty: Boolean
        get() = visibleRows().isEmpty()

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long {
        // During submit dispatch, removed positions are old
        // row-list indices: resolve those against the old rows
        // when the new ones cannot answer for that position (L4).
        val old = dispatchOldRows
        val current = visibleRows().getOrNull(position)
        return when {
            current != null &&
                (old == null || old.getOrNull(position) == current ||
                    current.rowKey in old.map { it.rowKey }.toSet()) ->
                stableIdForKey(current.rowKey)
            old?.getOrNull(position) != null ->
                stableIdForKey(old[position].rowKey)
            current != null -> stableIdForKey(current.rowKey)
            else -> RecyclerView.NO_ID
        }
    }

    /** Blank/duplicate ids make DiffUtil identity ambiguous:
     *  regenerate blanks, suffix duplicates within one list. */
    private fun normalizeIds(list: List<ChatItem>): List<ChatItem> {
        val seen = mutableSetOf<String>()
        fun renamed(item: ChatItem, newId: String): ChatItem = when (item) {
            is ChatItem.Message -> item.copy(id = newId)
            is ChatItem.ToolStep -> item.copy(id = newId)
            is ChatItem.Thinking -> item.copy(id = newId)
        }
        return list.map { item ->
            when {
                item.id.isBlank() ->
                    renamed(item, UUID.randomUUID().toString())
                !seen.add(keyOf(item)) -> {
                    var n = 2
                    var candidate = item.id + "#dup" + n
                    while (!seen.add(keyOf(renamed(item, candidate)))) {
                        n++
                        candidate = item.id + "#dup" + n
                    }
                    renamed(item, candidate)
                }
                else -> item
            }
        }
    }

    private fun assertMainThread() {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "ChatAdapter must only be mutated on the main thread"
        }
    }

    fun submit(rawItems: List<ChatItem>, sessionId: String = boundSessionId) {
        assertMainThread()
        // Full store keeps every activity item for the working
        // panel; DiffUtil only ever sees transcript rows
        // (bubbles + grouped Action history cards). Stamped
        // activity is interleaved into the transcript by time:
        // reload / chat-switch callers tail-append every turn's
        // steps + thinking after the last bubble, and grouping
        // that as-is merged all turns into one bottom card.
        // Bound the in-memory store: at most MAX_STEPS_PER_CHAT
        // tool steps survive a submit (oldest finished dropped
        // first; messages/thinking untouched). The persisted
        // transcript rebuilds anything dropped here.
        val normalized = normalizeIds(rawItems)
        val keptSteps = ActionHistoryRestore.capSteps(
            normalized.filterIsInstance<ChatItem.ToolStep>(),
        )
        val keptStepSet = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<ChatItem.ToolStep, Boolean>(),
        )
        keptStepSet.addAll(keptSteps)
        val newItems = ActionHistory.interleaveByTimestamp(
            normalized.filter { item ->
                item !is ChatItem.ToolStep || item in keptStepSet
            },
        )
        val old = synchronized(items) { items.toList() }
        val oldRows = ActionHistory.project(
            old, showToolActivityInChat, ::cachedStepOf,
        )
        val newRows = ActionHistory.project(
            newItems, showToolActivityInChat, ::cachedStepOf,
        )
        // Expanded-state overrides across the replacement: carry
        // by shared steps when a card re-anchored/split/merged,
        // auto-expand a failed card arriving via submit (the
        // upsert path already does), prune vanished cards. In
        // hidden mode the rows carry no groups, so resolve
        // against the grouped projection instead of wiping the
        // user's choices. Applied before dispatch so inserted /
        // changed cards bind with the right state.
        val oldGroups = if (showToolActivityInChat) {
            oldRows.filterIsInstance<ActionHistoryRow.Group>()
                .map { it.group }
        } else {
            ActionHistory.project(old, true, ::cachedStepOf)
                .filterIsInstance<ActionHistoryRow.Group>()
                .map { it.group }
        }
        val newGroups = if (showToolActivityInChat) {
            newRows.filterIsInstance<ActionHistoryRow.Group>()
                .map { it.group }
        } else {
            ActionHistory.project(newItems, true, ::cachedStepOf)
                .filterIsInstance<ActionHistoryRow.Group>()
                .map { it.group }
        }
        val sessionSwitched = lastSubmittedSessionId.isNotBlank() &&
            sessionId.isNotBlank() &&
            sessionId != lastSubmittedSessionId
        if (sessionId.isNotBlank()) {
            lastSubmittedSessionId = sessionId
        }
        // On a chat switch the old chat's Show/Hide choices are
        // dropped (failed cards still auto-expand via
        // resolveOverrides); same-chat reloads keep them.
        val previousOverrides = if (sessionSwitched) {
            emptyMap()
        } else {
            actionHistoryOverrides.toMap()
        }
        val resolvedOverrides = ActionHistory.resolveOverrides(
            oldGroups, newGroups, previousOverrides,
        )
        actionHistoryOverrides.clear()
        actionHistoryOverrides.putAll(resolvedOverrides)
        val oldRunning = anyRunningActivity(old)
        val newRunning = anyRunningActivity(newItems)
        val oldLastMessage =
            oldRows.indexOfLast { it is ActionHistoryRow.Message }
        val newLastMessage =
            newRows.indexOfLast { it is ActionHistoryRow.Message }
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldRows.size
            override fun getNewListSize(): Int = newRows.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                oldRows[oldPos].rowKey == newRows[newPos].rowKey
            // "Latest question" is part of the rendered content: a
            // message whose option buttons must retire (or revive)
            // counts as changed, so DiffUtil rebinds it. Without
            // this, submit() left the previous question tappable.
            // A card whose steps changed likewise rebinds in place
            // (same group id, new contents).
            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                oldRows[oldPos] == newRows[newPos] &&
                    (oldPos == oldLastMessage) ==
                    (newPos == newLastMessage)
        }, false)
        // Pre-assign stable ids for old + new so dispatch queries
        // never mint ids mid-dispatch.
        oldRows.forEach { stableIdForKey(it.rowKey) }
        newRows.forEach { stableIdForKey(it.rowKey) }
        synchronized(items) {
            dispatchOldRows = oldRows
            items.clear()
            items.addAll(newItems)
            itemSessionIds.clear()
            repeat(newItems.size) { itemSessionIds.add(sessionId) }
            itemKeys.clear()
            newItems.forEach { itemKeys.add(keyOf(it)) }
            recomputeLastMessageIndex()
            lastHasRunningActivity = hasRunningActivity()
        }
        try {
            diff.dispatchUpdatesTo(this)
        } finally {
            synchronized(items) { dispatchOldRows = null }
        }
        // Prune stable ids only AFTER dispatch: RecyclerView queries
        // removed positions during dispatch and must still resolve
        // them against the old mapping. (Overrides were already
        // resolved + pruned above.)
        synchronized(items) {
            val liveRowKeys = visibleRows().map { it.rowKey }.toSet()
            stableIds.keys.retainAll(liveRowKeys)
        }
        // The working chip derives from running activity, which
        // DiffUtil contents do not capture: a submit that flips
        // running-ness under an unchanged latest bubble must
        // rebind it or the chip goes stale.
        if (oldRunning != newRunning && newLastMessage >= 0) {
            notifyItemChanged(newLastMessage)
        }
        // Same for an override-only change (failure auto-expand /
        // carried choice) on a card DiffUtil saw as unchanged.
        val oldGroupIds = oldGroups.map { it.id }.toSet()
        newRows.forEachIndexed { index, row ->
            if (row is ActionHistoryRow.Group &&
                row.group.id in oldGroupIds &&
                previousOverrides[row.group.id] !=
                resolvedOverrides[row.group.id]
            ) {
                notifyItemChanged(index)
            }
        }
    }

    /** Append one item; returns the normalised item actually shown
     *  (blank/duplicate ids regenerated) so the host persists the
     *  same identity the adapter displays (L4). */
    fun add(
        rawItem: ChatItem,
        sessionId: String = boundSessionId,
    ): ChatItem {
        assertMainThread()
        // O(1) normalise against the live key set, not O(n) over
        // the whole list per append.
        val item = synchronized(items) {
            var candidate = rawItem
            if (candidate.id.isBlank()) {
                val newId = UUID.randomUUID().toString()
                candidate = when (candidate) {
                    is ChatItem.Message -> candidate.copy(id = newId)
                    is ChatItem.ToolStep -> candidate.copy(id = newId)
                    is ChatItem.Thinking -> candidate.copy(id = newId)
                }
            }
            if (keyOf(candidate) in itemKeys) {
                var n = 2
                var renamed = candidate
                while (keyOf(renamed) in itemKeys) {
                    val newId = candidate.id + "#dup" + n
                    renamed = when (candidate) {
                        is ChatItem.Message -> candidate.copy(id = newId)
                        is ChatItem.ToolStep -> candidate.copy(id = newId)
                        is ChatItem.Thinking -> candidate.copy(id = newId)
                    }
                    n++
                }
                candidate = renamed
            }
            candidate
        }
        val previousLastMessage = lastMessageIndex
        // An activity append joining the trailing run grows the
        // existing card (change), it does not insert a new row.
        val joinsExistingCard = ActionHistory.isActivity(item) &&
            showToolActivityInChat &&
            synchronized(items) {
                items.lastOrNull()?.let { ActionHistory.isActivity(it) }
                    ?: false
            }
        synchronized(items) {
            items.add(item)
            itemSessionIds.add(sessionId)
            itemKeys.add(keyOf(item))
            recomputeLastMessageIndex()
        }
        val rowIndex = rowIndexOfStore(items.lastIndex)
        when {
            rowIndex < 0 -> Unit // hidden activity: chip only, below
            joinsExistingCard -> notifyItemChanged(rowIndex)
            else -> notifyItemInserted(rowIndex)
        }
        if (item is ChatItem.Message) {
            if (previousLastMessage >= 0) {
                notifyItemChanged(previousLastMessage)
            }
        } else {
            notifyAfterActivityChange()
        }
        return item
    }

    /** Rebind visible rows (e.g. rotation changed the bubble width). */
    fun refreshWidths() {
        assertMainThread()
        val count = visibleRows().size
        if (count > 0) notifyItemRangeChanged(0, count)
    }

    /** Attach a pre-turn restore checkpoint id to the latest assistant bubble. */
    fun attachCheckpointToLatestAssistant(
        checkpointId: String,
        sessionId: String = boundSessionId,
    ): ChatItem.Message? {
        assertMainThread()
        if (checkpointId.isBlank()) return null
        var updatedMsg: ChatItem.Message? = null
        var storeIdx = -1
        synchronized(items) {
            for (i in items.indices.reversed()) {
                val item = items[i]
                if (item is ChatItem.Message &&
                    item.role == ChatItem.Role.ASSISTANT &&
                    (sessionId.isBlank() || itemSessionIds.getOrNull(i) == sessionId)
                ) {
                    if (item.checkpointId == checkpointId) return item
                    updatedMsg = item.copy(checkpointId = checkpointId)
                    items[i] = updatedMsg!!
                    storeIdx = i
                    recomputeLastMessageIndex()
                    break
                }
            }
        }
        if (storeIdx >= 0) {
            val rowIndex = rowIndexOfStore(storeIdx)
            if (rowIndex >= 0) notifyItemChanged(rowIndex)
        }
        return updatedMsg
    }

    /** Tool steps in the store (panel/feed), shown or not. */
    fun toolSteps(): List<ChatItem.ToolStep> =
        synchronized(items) { items.filterIsInstance<ChatItem.ToolStep>() }

    /**
     * Turn-end sweep: close every still-RUNNING tool step as
     * interrupted/cancelled (missed finish broadcast, stopped
     * turn) so no Action history card spins forever. Returns
     * how many steps were closed.
     */
    fun finishRunningToolSteps(nowMs: Long): Int {
        assertMainThread()
        val changedRows = mutableListOf<Int>()
        var closed = 0
        synchronized(items) {
            val swept = ActionHistoryRestore.sweepRunning(
                items.filterIsInstance<ChatItem.ToolStep>(), nowMs,
            )
            val sweptById = swept.associateBy { it.id }
            for (index in items.indices) {
                val item = items[index] as? ChatItem.ToolStep
                    ?: continue
                val replacement = sweptById[item.id] ?: continue
                if (replacement != item) {
                    items[index] = replacement
                    closed++
                    val row = rowIndexOfStore(index)
                    if (row >= 0 && row !in changedRows) {
                        changedRows.add(row)
                    }
                }
            }
            if (closed > 0) recomputeLastMessageIndex()
        }
        changedRows.forEach { notifyItemChanged(it) }
        if (closed > 0) notifyAfterActivityChange()
        return closed
    }

    /** Thinking rows in the store (working panel input). */
    fun thinkingSteps(): List<ChatItem.Thinking> =
        synchronized(items) { items.filterIsInstance<ChatItem.Thinking>() }

    /**
     * একই id-র টুল ধাপ থাকলে সেটি আপডেট করে, না থাকলে নতুন যোগ করে।
     * Merge semantics: a finish event that carries only the result
     * does not erase the arguments/start time the start event sent
     * (and vice versa), so the expanded card stays complete even
     * when the bridge sends each field exactly once.
     */
    fun upsertToolStep(
        rawStep: ChatItem.ToolStep,
        sessionId: String = boundSessionId,
    ) {
        assertMainThread()
        // Blank-id steps share one singleton id so later updates
        // match the earlier blank step instead of duplicating (L4).
        val step = if (rawStep.id.isBlank()) {
            rawStep.copy(id = BLANK_TOOL_STEP_ID)
        } else {
            rawStep
        }
        val index = synchronized(items) {
            items.indexOfFirst { it is ChatItem.ToolStep && it.id == step.id }
        }
        if (index >= 0) {
            val old = synchronized(items) {
                items[index] as ChatItem.ToolStep
            }
            val merged = mergeToolStep(old, step)
            synchronized(items) {
                items[index] = merged
                recomputeLastMessageIndex()
            }
            // A newly failed step opens its card once, on the
            // transition, so the error is never hidden behind
            // Show details — unless the user already chose.
            if (merged.status == ChatItem.ToolStatus.FAILED &&
                old.status != ChatItem.ToolStatus.FAILED
            ) {
                autoExpandCard(groupIdAtStoreIndex(index))
            }
            val rowIndex = rowIndexOfStore(index)
            if (rowIndex >= 0) notifyItemChanged(rowIndex)
            notifyAfterActivityChange()
        } else {
            val added = add(step, sessionId) as ChatItem.ToolStep
            if (added.status == ChatItem.ToolStatus.FAILED) {
                val addedIndex = synchronized(items) {
                    items.indexOfFirst {
                        it is ChatItem.ToolStep && it.id == added.id
                    }
                }
                autoExpandCard(groupIdAtStoreIndex(addedIndex))
                val rowIndex = rowIndexOfStore(addedIndex)
                if (rowIndex >= 0) notifyItemChanged(rowIndex)
            }
        }
    }

    /**
     * Move a Show/Hide override when its card re-anchors onto a
     * new first step (first step removed, or a finished thought
     * preserved under a derived id). No-op when the card identity
     * did not change or the new card already has a choice.
     */
    private fun carryOverride(oldGroupId: String?, newGroupId: String?) {
        if (oldGroupId == null || newGroupId == null ||
            oldGroupId == newGroupId
        ) {
            return
        }
        val override = actionHistoryOverrides.remove(oldGroupId)
            ?: return
        if (!actionHistoryOverrides.containsKey(newGroupId)) {
            actionHistoryOverrides[newGroupId] = override
        }
    }

    /** Expand a card for a failure, respecting a user toggle. */
    private fun autoExpandCard(groupId: String?) {
        if (groupId != null &&
            !actionHistoryOverrides.containsKey(groupId)
        ) {
            actionHistoryOverrides[groupId] = true
        }
    }

    private fun mergeToolStep(
        old: ChatItem.ToolStep,
        new: ChatItem.ToolStep,
    ): ChatItem.ToolStep = new.copy(
        // A stale RUNNING rebroadcast (start event replayed after
        // the finish) must not un-cancel / un-finish a terminal
        // step back into a spinner.
        status = if (old.cancelled &&
            new.status == ChatItem.ToolStatus.RUNNING
        ) {
            old.status
        } else {
            new.status
        },
        cancelled = new.cancelled || (old.cancelled &&
            new.status == ChatItem.ToolStatus.RUNNING),
        title = new.title.ifBlank { old.title },
        detail = new.detail.ifBlank { old.detail },
        toolName = new.toolName.ifBlank { old.toolName },
        argumentsSummary = new.argumentsSummary.ifBlank {
            old.argumentsSummary
        },
        resultSummary = new.resultSummary.ifBlank { old.resultSummary },
        errorSummary = new.errorSummary.ifBlank { old.errorSummary },
        startedAtMs = old.startedAtMs ?: new.startedAtMs,
        finishedAtMs = new.finishedAtMs
            ?: if (new.status == ChatItem.ToolStatus.RUNNING &&
                !old.cancelled
            ) {
                null
            } else {
                old.finishedAtMs
            },
        agentLabel = new.agentLabel.ifBlank { old.agentLabel },
        trainsOnPrompts = new.trainsOnPrompts || old.trainsOnPrompts,
        diffSummary = new.diffSummary.ifBlank { old.diffSummary },
    )

    /** Insert/update one thinking row by id (merge like tool steps). */
    fun upsertThinking(
        rawThinking: ChatItem.Thinking,
        sessionId: String = boundSessionId,
    ) {
        assertMainThread()
        val thinking = if (rawThinking.id.isBlank()) {
            rawThinking.copy(id = BLANK_THINKING_ID)
        } else {
            rawThinking
        }
        val index = synchronized(items) {
            items.indexOfFirst {
                it is ChatItem.Thinking && it.id == thinking.id
            }
        }
        if (index >= 0) {
            val old = synchronized(items) {
                items[index] as ChatItem.Thinking
            }
            val merged = thinking.copy(
                // A generic default label ("Thinking…" / the phase
                // wording) in the same phase must not overwrite a
                // meaningful label ("Queued…", the live tool
                // title); a phase change carries its own label.
                label = when {
                    thinking.label.isBlank() -> old.label
                    thinking.phase == old.phase &&
                        thinking.label in GENERIC_THINKING_LABELS &&
                        old.label.isNotBlank() &&
                        old.label !in GENERIC_THINKING_LABELS ->
                        old.label
                    else -> thinking.label
                },
                summary = thinking.summary.ifBlank { old.summary },
                modelLabel = thinking.modelLabel.ifBlank {
                    old.modelLabel
                },
                startedAtMs = old.startedAtMs ?: thinking.startedAtMs,
                errorSummary = thinking.errorSummary.ifBlank {
                    old.errorSummary
                },
                agentLabel = thinking.agentLabel.ifBlank {
                    old.agentLabel
                },
                trainsOnPrompts = thinking.trainsOnPrompts ||
                    old.trainsOnPrompts,
            )
            synchronized(items) {
                items[index] = merged
                recomputeLastMessageIndex()
            }
            if (merged.failed && !old.failed) {
                autoExpandCard(groupIdAtStoreIndex(index))
            }
            val rowIndex = rowIndexOfStore(index)
            if (rowIndex >= 0) notifyItemChanged(rowIndex)
            notifyAfterActivityChange()
        } else {
            val added = add(thinking, sessionId) as ChatItem.Thinking
            if (added.failed) {
                val addedIndex = synchronized(items) {
                    items.indexOfFirst {
                        it is ChatItem.Thinking && it.id == added.id
                    }
                }
                autoExpandCard(groupIdAtStoreIndex(addedIndex))
                val rowIndex = rowIndexOfStore(addedIndex)
                if (rowIndex >= 0) notifyItemChanged(rowIndex)
            }
        }
    }

    /**
     * Append one provider reasoning delta to a thinking row,
     * creating the row when absent. Summary is capped so a long
     * reasoning stream cannot grow the row without bound; the
     * display caps again at bind.
     */
    fun appendThinkingSummary(
        id: String,
        delta: String,
        sessionId: String = boundSessionId,
        modelLabel: String = "",
    ) {
        assertMainThread()
        if (delta.isEmpty()) return
        val existing = synchronized(items) {
            items.filterIsInstance<ChatItem.Thinking>()
                .firstOrNull { it.id == id }
        }
        if (existing == null) {
            upsertThinking(
                ChatItem.Thinking(
                    id = id,
                    summary = delta.take(MAX_THINKING_CHARS),
                    modelLabel = modelLabel,
                ),
                sessionId,
            )
        } else {
            upsertThinking(
                existing.copy(
                    summary = (existing.summary + delta)
                        .take(MAX_THINKING_CHARS),
                    modelLabel = modelLabel.ifBlank {
                        existing.modelLabel
                    },
                ),
                sessionId,
            )
        }
    }

    /**
     * Feed one live status line into the per-chat working row's
     * thinking summary (the THINKING PROCESS box + panel).
     * Deduped/generic-filtered by
     * [ActionHistory.thinkingSummaryDelta]; no row is created
     * for a line that adds nothing, and a finished row is never
     * reopened by a late status.
     */
    fun appendWorkingSummary(sessionId: String, line: String) {
        assertMainThread()
        val existing = workingRow(sessionId)
        if (existing != null && !existing.isRunning) return
        val delta = ActionHistory.thinkingSummaryDelta(
            existing?.summary.orEmpty(), line,
        )
        if (delta.isEmpty()) return
        appendThinkingSummary(
            workingRowId(sessionId), delta, sessionId,
        )
    }

    /** Finish a thinking row in place ("Thought for 0:12" / failed). */
    fun finishThinking(
        id: String,
        summary: String = "",
        failed: Boolean = false,
        cancelled: Boolean = false,
        errorSummary: String = "",
        sessionId: String = boundSessionId,
    ) {
        assertMainThread()
        val existing = synchronized(items) {
            items.filterIsInstance<ChatItem.Thinking>()
                .firstOrNull { it.id == id }
        } ?: return
        // First finish wins: a host state-sync may call this on
        // every refresh while idle; re-finishing would keep
        // moving finishedAtMs so "Thought for …" grows forever.
        if (!existing.isRunning) return
        upsertThinking(
            existing.copy(
                summary = summary.ifBlank { existing.summary },
                finishedAtMs = System.currentTimeMillis(),
                failed = failed,
                cancelled = cancelled,
                errorSummary = errorSummary.ifBlank {
                    existing.errorSummary
                },
            ),
            sessionId,
        )
    }

    /**
     * Remove a thinking item (turn ended, bubble replaced it).
     * Its card shrinks in place when other steps remain in the
     * run, and disappears only when it was the run's last step.
     */
    fun removeThinking(id: String) {
        assertMainThread()
        val found = synchronized(items) {
            items.indexOfFirst {
                it is ChatItem.Thinking && it.id == id
            }
        }
        if (found < 0) {
            notifyAfterActivityChange()
            return
        }
        val rowIndex = rowIndexOfStore(found)
        val oldGroupId = groupIdAtStoreIndex(found)
        val cardSurvives = synchronized(items) {
            val before = items.getOrNull(found - 1)
            val after = items.getOrNull(found + 1)
            (before != null && ActionHistory.isActivity(before)) ||
                (after != null && ActionHistory.isActivity(after))
        }
        synchronized(items) {
            items.removeAt(found)
            itemSessionIds.removeAt(found)
            itemKeys.remove("k:$id")
            recomputeLastMessageIndex()
        }
        // Removing the run's first step re-anchors the card id on
        // the next step; carry the user's Show/Hide choice over
        // so the card does not flip state under their finger.
        // Resolve the surviving card from the store neighbours,
        // not the visible row index (hidden mode has no row).
        if (oldGroupId != null && cardSurvives) {
            val neighbourIndex = synchronized(items) {
                when {
                    items.getOrNull(found - 1)?.let {
                        ActionHistory.isActivity(it)
                    } == true -> found - 1
                    items.getOrNull(found)?.let {
                        ActionHistory.isActivity(it)
                    } == true -> found
                    else -> -1
                }
            }
            carryOverride(
                oldGroupId,
                if (neighbourIndex >= 0) {
                    groupIdAtStoreIndex(neighbourIndex)
                } else {
                    null
                },
            )
        } else if (oldGroupId != null) {
            actionHistoryOverrides.remove(oldGroupId)
        }
        if (rowIndex >= 0) {
            if (cardSurvives && showToolActivityInChat) {
                notifyItemChanged(rowIndex)
            } else if (showToolActivityInChat) {
                notifyItemRemoved(rowIndex)
            }
        }
        notifyAfterActivityChange()
    }

    /**
     * Preserve a finished working row as history in place: it
     * keeps its position (its own turn's card), label, summary
     * and stamps under a derived id, freeing the per-chat working
     * id for the next turn. Deleting it here made the previous
     * turn's thought vanish from its card on the next send.
     */
    private fun preserveFinishedThinking(existing: ChatItem.Thinking) {
        val index = synchronized(items) {
            items.indexOfFirst {
                it is ChatItem.Thinking && it.id == existing.id
            }
        }
        if (index < 0) return
        val oldGroupId = groupIdAtStoreIndex(index)
        val takenIds = synchronized(items) {
            items.filterIsInstance<ChatItem.Thinking>()
                .map { it.id }.toSet()
        }
        val preserved = existing.copy(
            id = ActionHistory.preservedThinkingId(
                existing.id,
                existing.finishedAtMs ?: existing.startedAtMs,
                takenIds,
            ),
        )
        synchronized(items) {
            items[index] = preserved
            itemKeys.remove("k:" + existing.id)
            itemKeys.add("k:" + preserved.id)
            recomputeLastMessageIndex()
        }
        // The card may re-anchor on the preserved step's new id.
        carryOverride(oldGroupId, groupIdAtStoreIndex(index))
        val rowIndex = rowIndexOfStore(index)
        if (rowIndex >= 0) notifyItemChanged(rowIndex)
    }

    /**
     * Show/update the single per-chat working row. Call on prompt
     * send / TURN_STARTED and on every status/model/thinking event;
     * [hideWorking] on done/error. Re-showing after a finish starts
     * a fresh timer (the finished thought is preserved as history,
     * see [preserveFinishedThinking]); updating while running
     * keeps the original start so elapsed covers the whole turn.
     */
    fun showWorking(
        sessionId: String = boundSessionId,
        label: String = "Thinking…",
        summary: String = "",
        modelLabel: String = "",
        phase: ChatItem.ThinkingPhase = ChatItem.ThinkingPhase.THINKING,
        trainsOnPrompts: Boolean = false,
        startedAtMs: Long? = null,
    ) {
        assertMainThread()
        val id = workingRowId(sessionId)
        val existing = synchronized(items) {
            items.filterIsInstance<ChatItem.Thinking>()
                .firstOrNull { it.id == id }
        }
        // Effective label after the upsert merge guard: a generic
        // label in the same phase keeps the meaningful one, so it
        // still counts as an identical update.
        val effectiveLabel = when {
            existing == null || !existing.isRunning -> label
            label.isBlank() -> existing.label
            phase == existing.phase &&
                label in GENERIC_THINKING_LABELS &&
                existing.label.isNotBlank() &&
                existing.label !in GENERIC_THINKING_LABELS ->
                existing.label
            else -> label
        }
        if (existing != null && existing.isRunning &&
            effectiveLabel == existing.label &&
            existing.phase == phase &&
            summary.ifBlank { existing.summary } == existing.summary &&
            modelLabel.ifBlank { existing.modelLabel } ==
                existing.modelLabel &&
            (!trainsOnPrompts || existing.trainsOnPrompts)
        ) {
            // Identical update (host state-sync on every refresh):
            // no re-upsert, no chip-row rebind churn.
            setAssistantState(assistantName, working = true, label = label)
            return
        }
        if (existing != null && !existing.isRunning) {
            preserveFinishedThinking(existing)
        }
        upsertThinking(
            ChatItem.Thinking(
                id = id,
                label = label,
                summary = summary,
                modelLabel = modelLabel,
                phase = phase,
                // Running row keeps its start; a fresh row may
                // restore the turn's real start (chat switch /
                // recreate) instead of restarting the timer.
                startedAtMs = existing?.takeIf { it.isRunning }
                    ?.startedAtMs ?: startedAtMs
                    ?: System.currentTimeMillis(),
                trainsOnPrompts = trainsOnPrompts,
            ),
            sessionId,
        )
        setAssistantState(assistantName, working = true, label = label)
    }

    /** Alias with update intent; same merge as [showWorking]. */
    fun updateWorking(
        sessionId: String = boundSessionId,
        label: String = "Thinking…",
        summary: String = "",
        modelLabel: String = "",
        phase: ChatItem.ThinkingPhase = ChatItem.ThinkingPhase.THINKING,
        trainsOnPrompts: Boolean = false,
        startedAtMs: Long? = null,
    ) = showWorking(
        sessionId, label, summary, modelLabel, phase, trainsOnPrompts,
        startedAtMs,
    )

    /** The single per-chat working/thinking row, if present. */
    fun workingRow(
        sessionId: String = boundSessionId,
    ): ChatItem.Thinking? {
        val id = workingRowId(sessionId)
        return synchronized(items) {
            items.filterIsInstance<ChatItem.Thinking>()
                .firstOrNull { it.id == id }
        }
    }

    /**
     * End the working row. [keepRow] leaves the finished
     * thinking step (with summary) in the store, so it stays
     * in the Action history card and the working panel;
     * otherwise it is removed as the answer bubble lands and
     * its card shrinks/disappears accordingly.
     */
    fun hideWorking(
        sessionId: String = boundSessionId,
        summary: String = "",
        failed: Boolean = false,
        cancelled: Boolean = false,
        errorSummary: String = "",
        keepRow: Boolean = false,
    ) {
        assertMainThread()
        val id = workingRowId(sessionId)
        val existing = workingRow(sessionId)
        if (existing == null && !isWorking) return
        if (keepRow) {
            if (existing?.isRunning == true) {
                finishThinking(
                    id, summary, failed, cancelled, errorSummary,
                    sessionId,
                )
            }
        } else if (existing != null) {
            removeThinking(id)
        }
        setAssistantState(assistantName, working = false)
    }

    private fun workingRowId(sessionId: String): String =
        WORKING_ROW_PREFIX + sessionId.ifBlank { "current" }

    /**
     * Full store copy, activity items included, safe to take off
     * the main thread. This is the working panel's source
     * (liveToolSteps), grouped card or not.
     */
    fun snapshot(): List<ChatItem> = synchronized(items) { items.toList() }

    /** Store items contributing to the transcript right now
     *  (activity included while its cards are shown). */
    fun visibleSnapshot(): List<ChatItem> =
        synchronized(items) { visibleItemsLocked() }

    override fun getItemViewType(position: Int): Int =
        when (visibleRows().getOrNull(position)) {
            is ActionHistoryRow.Group -> VIEW_ACTION_HISTORY
            else -> VIEW_MESSAGE
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            // Built in code: this slice adds no layout resource.
            VIEW_ACTION_HISTORY ->
                ActionHistoryHolder(actionHistoryCardView(parent))
            else -> MessageHolder(
                inflater.inflate(R.layout.item_message, parent, false),
            )
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        (holder as? ActionHistoryHolder)?.stopTicker()
        super.onViewRecycled(holder)
    }

    override fun onViewDetachedFromWindow(holder: RecyclerView.ViewHolder) {
        (holder as? ActionHistoryHolder)?.stopTicker()
        super.onViewDetachedFromWindow(holder)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val row = visibleRows().getOrNull(position)
        val isLatest = position == lastMessageIndex
        when (row) {
            is ActionHistoryRow.Message -> (holder as MessageHolder)
                .bind(row.item, isLatest, sessionIdAt(position))
            is ActionHistoryRow.Group ->
                (holder as ActionHistoryHolder).bind(row.group)
            null -> Unit
        }
    }

    override fun getItemCount(): Int = visibleRows().size

    private inner class MessageHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val root = view as LinearLayout
        private val tvRole: TextView = view.findViewById(R.id.tvRole)
        private val bubble: LinearLayout = view.findViewById(R.id.bubble)
        private val tvMessage: TextView = view.findViewById(R.id.tvMessage)
        private val tvTrainLabel: TextView = view.findViewById(R.id.tvTrainLabel)
        private val btnUndoCheckpoint: Button = view.findViewById(R.id.btnUndoCheckpoint)
        private val optionsContainer: LinearLayout = view.findViewById(R.id.optionsContainer)
        private val tvTime: TextView = view.findViewById(R.id.tvTime)

        // Avatar + name + working chip header, built in code (no
        // layout edit in this slice): tvRole moves into the row so
        // assistant bubbles always show who is speaking and, on the
        // live bubble, that it is still working.
        private val headerRow: LinearLayout
        private val avatarView: AvatarView
        private val workingChip: TextView
        private var boundAvatarGeneration: Int = -1

        init {
            val ctx = view.context
            // Avatar + chip are visual only: the whole header row
            // is the single 48dp accessibility/tap stop (a 28dp
            // clickable avatar nested inside it was a second,
            // undersized stop doing the same thing).
            avatarView = AvatarView(ctx).apply {
                showStatusDot = true
                isClickable = false
                isFocusable = false
                importantForAccessibility =
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO
                layoutParams = LinearLayout.LayoutParams(
                    dp(ctx, 28), dp(ctx, 28),
                ).apply { marginEnd = dp(ctx, 8) }
            }
            workingChip = TextView(ctx).apply {
                textSize = 11f
                // One line, ellipsized: a long tool title as the
                // working label used to push the chip (and the
                // header row) past the 360dp screen edge.
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                importantForAccessibility =
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO
                setTextColor(ContextCompat.getColor(ctx, R.color.success))
                setPadding(dp(ctx, 8), dp(ctx, 2), dp(ctx, 8), dp(ctx, 2))
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(ctx, 8) }
            }
            root.removeView(tvRole)
            tvRole.maxLines = 1
            tvRole.ellipsize = TextUtils.TruncateAt.END
            tvRole.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            headerRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(ctx, 2) }
                addView(avatarView)
                addView(tvRole)
                addView(workingChip)
            }
            root.addView(headerRow, 0)
        }

        fun bind(
            item: ChatItem.Message,
            isLatestMessage: Boolean,
            itemSessionId: String,
        ) {
            val ctx = itemView.context
            val isUser = item.role == ChatItem.Role.USER
            val align = if (isUser) Gravity.END else Gravity.START
            root.gravity = align
            for (child in listOf<View>(headerRow, bubble, tvTime)) {
                (child.layoutParams as? LinearLayout.LayoutParams)?.gravity = align
            }
            headerRow.gravity = align or Gravity.CENTER_VERTICAL
            val showAvatar = item.role == ChatItem.Role.ASSISTANT ||
                item.role == ChatItem.Role.ERROR
            avatarView.visibility = if (showAvatar) View.VISIBLE else View.GONE
            // Whole assistant header (avatar + name + working
            // chip) is the tap target that opens the working
            // panel (full activity detail; the grouped Action
            // history card sits in the transcript itself).
            // Cleared on user/system rows so a recycled holder
            // never opens the panel from the wrong bubble.
            headerRow.isClickable = showAvatar
            headerRow.isFocusable = showAvatar
            // 48dp tap/a11y target when it opens the panel; the
            // name/chip text rides in the header's description so
            // the header is one accessibility stop, not three.
            headerRow.minimumHeight =
                if (showAvatar) dp(ctx, 48) else 0
            tvRole.importantForAccessibility = if (showAvatar) {
                View.IMPORTANT_FOR_ACCESSIBILITY_NO
            } else {
                View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            }
            headerRow.setOnClickListener(
                if (showAvatar) {
                    View.OnClickListener { onAvatarClick?.invoke() }
                } else {
                    null
                },
            )
            val effectiveName = assistantName.ifBlank {
                AvatarStore.assistantDisplayName(ctx)
            }
            val effectiveWorking = isWorking ||
                (isLatestMessage && hasRunningActivity())
            if (showAvatar) {
                if (boundAvatarGeneration != avatarGeneration) {
                    boundAvatarGeneration = avatarGeneration
                    avatarView.refresh(effectiveName)
                } else {
                    avatarView.avatarName = effectiveName
                }
                avatarView.isWorking = effectiveWorking && isLatestMessage
            }
            val showWorkingChip = effectiveWorking && isLatestMessage &&
                item.role == ChatItem.Role.ASSISTANT
            workingChip.visibility =
                if (showWorkingChip) View.VISIBLE else View.GONE
            if (showWorkingChip) {
                workingChip.maxWidth =
                    (ctx.resources.displayMetrics.widthPixels * 0.52f)
                        .toInt()
                workingChip.text = "● " + workingLabel.ifBlank {
                    ctx.getString(R.string.agent_working)
                }
                workingChip.background =
                    rounded(ctx, R.color.success_container, radiusDp = 10f)
            }
            headerRow.contentDescription = if (showAvatar) {
                buildString {
                    append(effectiveName)
                    if (showWorkingChip) {
                        append(", ").append(
                            workingLabel.ifBlank {
                                ctx.getString(R.string.agent_working)
                            },
                        )
                    }
                    append(" — tap to see what it is doing")
                }
            } else {
                null
            }

            tvRole.text = when {
                item.role == ChatItem.Role.ASSISTANT -> effectiveName
                else -> ctx.getString(
                    when (item.role) {
                        ChatItem.Role.USER -> R.string.call_you
                        ChatItem.Role.ASSISTANT -> R.string.call_assistant
                        ChatItem.Role.SYSTEM -> R.string.role_system
                        ChatItem.Role.ERROR -> R.string.role_error
                    },
                )
            }
            tvMessage.text = item.text
            // Chip-only bubble (blank reply text, training lane): no
            // empty text line above the label.
            tvMessage.visibility = if (item.text.isBlank()) View.GONE else View.VISIBLE
            tvTrainLabel.visibility =
                if (item.trainsOnPrompts) View.VISIBLE else View.GONE
            if (item.trainsOnPrompts) {
                tvTrainLabel.background =
                    rounded(ctx, R.color.primary_container, radiusDp = 8f)
            }
            tvTime.text = timeFormat().format(Date(item.timestampMs))

            val bubbleColor = when (item.role) {
                ChatItem.Role.USER -> R.color.bubble_user
                ChatItem.Role.ERROR -> R.color.bubble_error
                else -> R.color.bubble_assistant
            }
            val textColor = when (item.role) {
                ChatItem.Role.USER -> R.color.bubble_user_text
                ChatItem.Role.ERROR -> R.color.bubble_error_text
                else -> R.color.bubble_assistant_text
            }
            // 24dp radius (values/dimens.xml chat_bubble_radius):
            // screenshot order, big rounded bubbles.
            bubble.background = rounded(ctx, bubbleColor, radiusDp = 24f)
            tvMessage.setTextColor(ContextCompat.getColor(ctx, textColor))
            // 360px স্ক্রিনে বাবল যেন পুরো প্রস্থ না নেয়।
            tvMessage.maxWidth = (ctx.resources.displayMetrics.widthPixels * 0.78f).toInt()
            tvTrainLabel.maxWidth = tvMessage.maxWidth

            val checkpointId = item.checkpointId?.takeIf { it.isNotBlank() }
            val showUndo = item.role == ChatItem.Role.ASSISTANT &&
                checkpointId != null &&
                onUndoCheckpoint != null
            if (showUndo && checkpointId != null) {
                btnUndoCheckpoint.visibility = View.VISIBLE
                btnUndoCheckpoint.background = roundedStroke(
                    ctx,
                    R.color.secondary_container,
                    R.color.btn_tonal_stroke,
                    16f,
                )
                btnUndoCheckpoint.setTextColor(
                    ContextCompat.getColor(ctx, R.color.on_secondary_container),
                )
                btnUndoCheckpoint.contentDescription =
                    ctx.getString(R.string.restore) + " changes before this reply"
                btnUndoCheckpoint.setOnClickListener {
                    onUndoCheckpoint?.invoke(checkpointId)
                }
            } else {
                btnUndoCheckpoint.visibility = View.GONE
                btnUndoCheckpoint.setOnClickListener(null)
            }

            optionsContainer.removeAllViews()
            if (item.options.isEmpty()) {
                optionsContainer.visibility = View.GONE
            } else {
                optionsContainer.visibility = View.VISIBLE
                // Only the latest message's question is still open.
                // Older option buttons render disabled: tapping one
                // weeks later must not fire it as a fresh turn.
                val isLatest = isLatestMessage &&
                    item.role == ChatItem.Role.ASSISTANT
                for (option in item.options) {
                    val button = Button(ctx).apply {
                        text = option
                        textSize = 15f
                        isAllCaps = false
                        isEnabled = isLatest
                        alpha = if (isLatest) 1f else 0.45f
                        minHeight = dp(ctx, 48)
                        maxWidth = (ctx.resources.displayMetrics.widthPixels * 0.78f).toInt()
                        setTextColor(ContextCompat.getColor(ctx, R.color.on_primary_container))
                        setPadding(dp(ctx, 16), dp(ctx, 8), dp(ctx, 16), dp(ctx, 8))
                        background = rounded(ctx, R.color.primary_container, radiusDp = 20f)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { topMargin = dp(ctx, 6) }
                        if (isLatest) {
                            // This item's own session, never the
                            // adapter's current binding (H2).
                            val bound = itemSessionId
                            setOnClickListener { onOption(option, bound) }
                        }
                    }
                    optionsContainer.addView(button)
                }
            }
        }
    }

    /** Programmatic Action history card view (no layout resource). */
    private fun actionHistoryCardView(parent: ViewGroup): View {
        val ctx = parent.context
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 14), dp(ctx, 10), dp(ctx, 14), dp(ctx, 12))
            layoutParams = RecyclerView.LayoutParams(
                RecyclerView.LayoutParams.MATCH_PARENT,
                RecyclerView.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = dp(ctx, 12)
                marginEnd = dp(ctx, 12)
                topMargin = dp(ctx, 4)
                bottomMargin = dp(ctx, 4)
            }
        }
    }

    /**
     * Grouped "Action history" card for one contiguous activity
     * run (site parity). Two-line header so the title never
     * truncates at 360dp: title + "N steps" pill on line one,
     * Show/Hide details pill + elapsed pill on line two (no
     * chevron — the details pill already says the state). The
     * whole header is the single 48dp+ tap/accessibility stop;
     * its children are visual only. Expanded body lists the
     * latest [ActionHistory.MAX_RENDERED_STEPS] steps (icon,
     * title, green ✓ / spinner / ✕, `type: command|thought`,
     * `HH:mm:ss`) with INPUT / PARAMETERS or THINKING PROCESS
     * & PLAN boxes, reusing unchanged step views across rebinds
     * so a live append rebuilds only the changed step.
     * Expanded by default while running; the user's toggle is
     * kept in [actionHistoryOverrides] so it survives rebinds
     * and step appends. Detail text arrives scrubbed + capped
     * from [ActionHistory]; this holder only paints it.
     */
    private inner class ActionHistoryHolder(view: View) :
        RecyclerView.ViewHolder(view) {
        private val root = view as LinearLayout
        private val headerRow: LinearLayout
        private val stepsPill: TextView
        private val detailsButton: TextView
        private val elapsedView: Chronometer
        private val dividerView: View
        private val introView: TextView
        private val omittedView: TextView
        private val stepsContainer: LinearLayout
        private var boundGroup: ActionHistoryGroup? = null

        /**
         * Painted step views by step id, with the step they were
         * built from: an unchanged step reuses its view on the
         * next bind instead of recreating every TextView/box.
         * Pruned to the rendered window on each expanded bind.
         */
        private val stepViewCache =
            mutableMapOf<String, Pair<ActionHistoryStep, View>>()

        init {
            val ctx = view.context
            fun visualOnly(child: View): View = child.apply {
                importantForAccessibility =
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            headerRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                minimumHeight = dp(ctx, 48)
                isClickable = true
                isFocusable = true
                setOnClickListener { toggleDetails() }
            }
            val titleRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            titleRow.addView(visualOnly(TextView(ctx).apply {
                text = "▤"
                textSize = 15f
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(ctx, R.color.primary))
                layoutParams = LinearLayout.LayoutParams(
                    dp(ctx, 24), LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            }))
            titleRow.addView(visualOnly(TextView(ctx).apply {
                text = ActionHistory.TITLE
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(
                    ContextCompat.getColor(ctx, R.color.text_primary),
                )
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                )
            }))
            stepsPill = TextView(ctx).apply {
                textSize = 11f
                maxLines = 1
                gravity = Gravity.CENTER
                setTextColor(
                    ContextCompat.getColor(ctx, R.color.text_secondary),
                )
                setPadding(dp(ctx, 8), dp(ctx, 3), dp(ctx, 8), dp(ctx, 3))
                background = rounded(ctx, R.color.surface_container_high, 10f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(ctx, 6) }
            }
            titleRow.addView(visualOnly(stepsPill))
            headerRow.addView(titleRow)

            val actionRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginStart = dp(ctx, 24)
                    topMargin = dp(ctx, 6)
                }
            }
            detailsButton = TextView(ctx).apply {
                textSize = 12f
                maxLines = 1
                gravity = Gravity.CENTER
                setTextColor(
                    ContextCompat.getColor(ctx, R.color.text_primary),
                )
                setPadding(dp(ctx, 10), dp(ctx, 6), dp(ctx, 10), dp(ctx, 6))
                background = roundedStroke(
                    ctx, R.color.surface_container_high,
                    R.color.outline_variant, 10f,
                )
                // Visual pill only: the header is the one stop.
                isClickable = false
                isFocusable = false
            }
            actionRow.addView(visualOnly(detailsButton))
            elapsedView = Chronometer(ctx).apply {
                textSize = 12f
                maxLines = 1
                gravity = Gravity.CENTER
                setTextColor(
                    ContextCompat.getColor(ctx, R.color.text_secondary),
                )
                setPadding(dp(ctx, 8), dp(ctx, 3), dp(ctx, 8), dp(ctx, 3))
                background = rounded(ctx, R.color.surface_container_high, 10f)
                // Chronometer ticks each second while running;
                // paint the site-style "4s" label instead of its
                // default MM:SS format.
                setOnChronometerTickListener { chronometer ->
                    boundGroup?.let { group ->
                        chronometer.text = group.elapsedLabel(
                            System.currentTimeMillis(),
                        )
                    }
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(ctx, 8) }
            }
            actionRow.addView(visualOnly(elapsedView))
            headerRow.addView(actionRow)
            root.addView(headerRow)

            dividerView = View(ctx).apply {
                setBackgroundColor(
                    ContextCompat.getColor(ctx, R.color.divider),
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(ctx, 1),
                ).apply { topMargin = dp(ctx, 6) }
            }
            root.addView(dividerView)
            introView = TextView(ctx).apply {
                text = ActionHistory.INTRO
                textSize = 13f
                setTextColor(
                    ContextCompat.getColor(ctx, R.color.text_primary),
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(ctx, 10) }
            }
            root.addView(introView)
            omittedView = TextView(ctx).apply {
                textSize = 11f
                setTextColor(
                    ContextCompat.getColor(ctx, R.color.text_hint),
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(ctx, 8) }
            }
            root.addView(omittedView)
            stepsContainer = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            }
            root.addView(stepsContainer)
        }

        fun stopTicker() {
            elapsedView.stop()
        }

        private fun toggleDetails() {
            // The user tapped the card as painted, so resolve by
            // the bound card's identity — bindingAdapterPosition
            // is NO_POSITION during layout/removal animations
            // (the old code then stored the toggle but never
            // rebound, so the tap looked dead), and a stale
            // position can point at a different card entirely.
            // Steps may have appended since bind, so read the
            // current group for that id; if the card is gone
            // (chat switched under a recycled holder) do nothing
            // instead of toggling a card that is not on screen.
            val boundId = boundGroup?.id ?: return
            val rows = visibleRows()
            val pos = rows.indexOfFirst {
                it is ActionHistoryRow.Group && it.group.id == boundId
            }
            if (pos < 0) return
            val current = (rows[pos] as ActionHistoryRow.Group).group
            actionHistoryOverrides[current.id] =
                ActionHistory.toggledExpanded(
                    current, actionHistoryOverrides[current.id],
                )
            notifyItemChanged(pos)
        }

        fun bind(group: ActionHistoryGroup) {
            val ctx = itemView.context
            boundGroup = group
            root.background = roundedStroke(
                ctx, R.color.surface_container_low,
                R.color.outline_variant, 16f,
            )
            val expanded = ActionHistory.isExpanded(
                group, actionHistoryOverrides[group.id],
            )
            stepsPill.text = group.stepsLabel
            stepsPill.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    when {
                        // A collapsed card must still hint at a
                        // failed step (no chevron to colour now).
                        group.hasFailed && !expanded -> R.color.error
                        group.isRunning -> R.color.info
                        else -> R.color.text_secondary
                    },
                ),
            )
            detailsButton.text =
                ActionHistory.detailsButtonLabel(expanded)

            val nowMs = System.currentTimeMillis()
            val elapsed = group.elapsedLabel(nowMs)
            elapsedView.stop()
            elapsedView.visibility =
                if (elapsed.isBlank()) View.GONE else View.VISIBLE
            elapsedView.text = elapsed
            val started = group.startedAtMs
            if (group.isRunning && started != null) {
                elapsedView.base = SystemClock.elapsedRealtime() -
                    (nowMs - started).coerceAtLeast(0L)
                elapsedView.start()
            }

            dividerView.visibility =
                if (expanded) View.VISIBLE else View.GONE
            introView.visibility =
                if (expanded) View.VISIBLE else View.GONE
            val omitted = group.omittedStepCount
            omittedView.visibility =
                if (expanded && omitted > 0) View.VISIBLE else View.GONE
            if (omitted > 0) {
                omittedView.text = "…and $omitted earlier " +
                    if (omitted == 1) "step" else "steps" +
                    " not shown here"
            }
            renderSteps(group, expanded)
            // One accessibility stop for the whole header: title,
            // steps, elapsed, state and the tap action. Children
            // are visual-only, so nothing repeats underneath.
            headerRow.contentDescription = buildString {
                append(ActionHistory.TITLE).append(", ")
                append(group.stepsLabel)
                if (elapsed.isNotBlank()) append(", ").append(elapsed)
                if (group.isRunning) append(", running")
                if (group.hasFailed) append(", has a failed step")
                append(
                    if (expanded) {
                        ", details shown, tap to hide details"
                    } else {
                        ", details hidden, tap to show details"
                    },
                )
            }
        }

        /**
         * Paint the expanded steps incrementally: unchanged steps
         * reuse their cached view, only new/changed steps build
         * views, and an identical rebind touches no children at
         * all. Collapsed keeps the cache (container GONE) so
         * re-expanding is free; the rendered window is capped by
         * [ActionHistory.MAX_RENDERED_STEPS] regardless.
         */
        private fun renderSteps(
            group: ActionHistoryGroup,
            expanded: Boolean,
        ) {
            if (!expanded) {
                stepsContainer.visibility = View.GONE
                return
            }
            stepsContainer.visibility = View.VISIBLE
            val desired = group.renderedSteps.map { step ->
                val cached = stepViewCache[step.id]
                if (cached != null && cached.first == step) {
                    cached.second
                } else {
                    stepView(step).also { view ->
                        stepViewCache[step.id] = step to view
                    }
                }
            }
            val liveIds = group.renderedSteps.map { it.id }.toSet()
            stepViewCache.keys.retainAll(liveIds)
            val current = (0 until stepsContainer.childCount).map {
                stepsContainer.getChildAt(it)
            }
            if (current == desired) return
            stepsContainer.removeAllViews()
            desired.forEach { stepsContainer.addView(it) }
        }

        private fun stepView(step: ActionHistoryStep): View {
            val ctx = itemView.context
            val column = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(ctx, 14) }
            }
            val clock = step.clockLabel()
            val titleRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            titleRow.addView(TextView(ctx).apply {
                importantForAccessibility =
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO
                text = step.type.icon
                textSize = if (step.type ==
                    ActionHistoryStepType.THOUGHT
                ) {
                    15f
                } else {
                    12f
                }
                typeface = Typeface.MONOSPACE
                gravity = Gravity.CENTER
                setTextColor(
                    ContextCompat.getColor(
                        ctx,
                        if (step.type == ActionHistoryStepType.THOUGHT) {
                            R.color.warning
                        } else {
                            R.color.info
                        },
                    ),
                )
                layoutParams = LinearLayout.LayoutParams(
                    dp(ctx, 26), LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            })
            titleRow.addView(TextView(ctx).apply {
                text = step.title
                // One accessibility stop per step: title, status,
                // type, clock and subtitle in one description;
                // icon/meta/status glyph are visual only.
                contentDescription = buildString {
                    append(step.title)
                    append(", ").append(step.status.name.lowercase())
                    append(", ").append(step.typeLabel)
                    if (clock.isNotBlank()) {
                        append(", ").append(clock)
                    }
                    if (step.subtitle.isNotBlank()) {
                        append(", ").append(step.subtitle)
                    }
                }
                textSize = 14f
                setTextColor(
                    ContextCompat.getColor(ctx, R.color.text_primary),
                )
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                )
            })
            titleRow.addView(statusView(step))
            column.addView(titleRow)

            column.addView(TextView(ctx).apply {
                importantForAccessibility =
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO
                text = if (clock.isBlank()) {
                    step.typeLabel
                } else {
                    step.typeLabel + "   " + clock
                }
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setTextColor(
                    ContextCompat.getColor(ctx, R.color.text_hint),
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginStart = dp(ctx, 26)
                    topMargin = dp(ctx, 2)
                }
            })
            if (step.subtitle.isNotBlank()) {
                column.addView(TextView(ctx).apply {
                    importantForAccessibility =
                        View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    text = step.subtitle
                    textSize = 11f
                    setTextColor(
                        ContextCompat.getColor(
                            ctx, R.color.text_secondary,
                        ),
                    )
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        marginStart = dp(ctx, 26)
                        topMargin = dp(ctx, 2)
                    }
                })
            }
            for (box in step.boxes) {
                column.addView(boxView(box))
            }
            return column
        }

        /** Green ✓ disc when done; spinner / ✕ / ⊘ / • otherwise. */
        private fun statusView(step: ActionHistoryStep): View {
            val ctx = itemView.context
            val frame = FrameLayout(ctx).apply {
                // Status rides in the step title's description.
                importantForAccessibility =
                    View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                layoutParams = LinearLayout.LayoutParams(
                    dp(ctx, 26), dp(ctx, 26),
                ).apply { marginStart = dp(ctx, 6) }
            }
            if (step.isRunning) {
                frame.addView(
                    ProgressBar(ctx).apply {
                        isIndeterminate = true
                        indeterminateTintList = ColorStateList.valueOf(
                            ContextCompat.getColor(ctx, R.color.info),
                        )
                    },
                    FrameLayout.LayoutParams(
                        dp(ctx, 18), dp(ctx, 18), Gravity.CENTER,
                    ),
                )
                return frame
            }
            val (glyph, colorRes, containerRes) = when (step.status) {
                ActionHistoryStepStatus.DONE ->
                    Triple("✓", R.color.success, R.color.success_container)
                ActionHistoryStepStatus.FAILED ->
                    Triple("✕", R.color.error, R.color.error_container)
                ActionHistoryStepStatus.CANCELLED ->
                    Triple("⊘", R.color.warning, R.color.warning_container)
                ActionHistoryStepStatus.INFO ->
                    Triple("•", R.color.info, R.color.info_container)
                ActionHistoryStepStatus.RUNNING ->
                    Triple("", R.color.info, R.color.info_container)
            }
            frame.addView(
                TextView(ctx).apply {
                    text = glyph
                    textSize = 12f
                    setTypeface(typeface, Typeface.BOLD)
                    gravity = Gravity.CENTER
                    setTextColor(ContextCompat.getColor(ctx, colorRes))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(
                            ContextCompat.getColor(ctx, containerRes),
                        )
                    }
                },
                FrameLayout.LayoutParams(
                    dp(ctx, 22), dp(ctx, 22), Gravity.CENTER,
                ),
            )
            return frame
        }

        private fun boxView(box: ActionHistoryBox): View {
            val ctx = itemView.context
            val (bgRes, labelRes, bodyRes) = when (box.tone) {
                ActionHistoryBoxTone.THINKING -> Triple(
                    R.color.warning_container,
                    R.color.on_warning_container,
                    R.color.on_warning_container,
                )
                ActionHistoryBoxTone.ERROR -> Triple(
                    R.color.error_container,
                    R.color.on_error_container,
                    R.color.on_error_container,
                )
                ActionHistoryBoxTone.INPUT,
                ActionHistoryBoxTone.RESULT,
                ActionHistoryBoxTone.DIFF,
                -> Triple(
                    R.color.surface_container_lowest,
                    R.color.text_hint,
                    R.color.text_primary,
                )
            }
            val renderedBody: CharSequence = if (box.tone == ActionHistoryBoxTone.DIFF) {
                formatDiffSpannable(ctx, box.body)
            } else {
                box.body
            }
            return LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(ctx, 10), dp(ctx, 8), dp(ctx, 10), dp(ctx, 8))
                background = roundedStroke(
                    ctx, bgRes, R.color.outline_variant, 10f,
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginStart = dp(ctx, 26)
                    topMargin = dp(ctx, 8)
                }
                addView(TextView(ctx).apply {
                    text = box.label
                    textSize = 10f
                    typeface = Typeface.MONOSPACE
                    letterSpacing = 0.08f
                    setTextColor(ContextCompat.getColor(ctx, labelRes))
                })
                addView(TextView(ctx).apply {
                    text = renderedBody
                    textSize = 12f
                    typeface = Typeface.MONOSPACE
                    setTextIsSelectable(true)
                    setLineSpacing(0f, 1.15f)
                    setTextColor(ContextCompat.getColor(ctx, bodyRes))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(ctx, 4) }
                })
            }
        }

        private fun formatDiffSpannable(
            ctx: android.content.Context,
            diffText: String,
        ): CharSequence {
            val addBg = ContextCompat.getColor(ctx, R.color.diff_add_bg)
            val addFg = ContextCompat.getColor(ctx, R.color.diff_add_text)
            val delBg = ContextCompat.getColor(ctx, R.color.diff_del_bg)
            val delFg = ContextCompat.getColor(ctx, R.color.diff_del_text)
            val hunkFg = ContextCompat.getColor(ctx, R.color.diff_hunk_text)
            val ssb = SpannableStringBuilder()
            val lines = diffText.split('\n')
            for ((index, line) in lines.withIndex()) {
                val start = ssb.length
                ssb.append(line)
                val end = ssb.length
                if (end > start) {
                    when {
                        line.startsWith("+++") || line.startsWith("---") -> {
                            ssb.setSpan(
                                StyleSpan(Typeface.BOLD),
                                start,
                                end,
                                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                            )
                        }
                        line.startsWith("@@") -> {
                            ssb.setSpan(
                                ForegroundColorSpan(hunkFg),
                                start,
                                end,
                                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                            )
                            ssb.setSpan(
                                StyleSpan(Typeface.BOLD),
                                start,
                                end,
                                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                            )
                        }
                        line.startsWith("+") -> {
                            ssb.setSpan(
                                BackgroundColorSpan(addBg),
                                start,
                                end,
                                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                            )
                            ssb.setSpan(
                                ForegroundColorSpan(addFg),
                                start,
                                end,
                                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                            )
                        }
                        line.startsWith("-") -> {
                            ssb.setSpan(
                                BackgroundColorSpan(delBg),
                                start,
                                end,
                                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                            )
                            ssb.setSpan(
                                ForegroundColorSpan(delFg),
                                start,
                                end,
                                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                            )
                        }
                    }
                }
                if (index < lines.lastIndex) {
                    ssb.append('\n')
                }
            }
            return ssb
        }
    }

    /** Rounded fill + 1dp stroke (card / button / detail box). */
    private fun roundedStroke(
        ctx: android.content.Context,
        colorRes: Int,
        strokeRes: Int,
        radiusDp: Float,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusDp * ctx.resources.displayMetrics.density
        setColor(ContextCompat.getColor(ctx, colorRes))
        setStroke(dp(ctx, 1), ContextCompat.getColor(ctx, strokeRes))
    }

    private fun dp(ctx: android.content.Context, value: Int): Int =
        (value * ctx.resources.displayMetrics.density).toInt()

    private fun rounded(ctx: android.content.Context, colorRes: Int, radiusDp: Float): GradientDrawable {
        // Cache the prototype; each view still gets its own drawable
        // instance (a shared instance's bounds are mutated per view).
        val prototype = drawableCache.getOrPut(colorRes to radiusDp) {
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radiusDp * ctx.resources.displayMetrics.density
                setColor(ContextCompat.getColor(ctx, colorRes))
            }
        }
        return (prototype.constantState?.newDrawable()?.mutate()
            as? GradientDrawable) ?: prototype
    }

    private companion object {
        const val BLANK_TOOL_STEP_ID = "blank-tool-step"
        const val BLANK_THINKING_ID = "blank-thinking"
        const val WORKING_ROW_PREFIX = "working-"
        const val MAX_THINKING_CHARS = 8_000
        const val VIEW_MESSAGE = 1
        const val VIEW_ACTION_HISTORY = 2

        /** Phase-default thinking labels (see upsertThinking). */
        val GENERIC_THINKING_LABELS: Set<String> =
            ChatItem.ThinkingPhase.entries.map { it.label }.toSet() +
                "Thinking…"

        // SimpleDateFormat is not thread-safe; never share one instance.
        private val TIME_FORMAT = ThreadLocal.withInitial {
            SimpleDateFormat("HH:mm", Locale.US)
        }

        fun timeFormat(): SimpleDateFormat = TIME_FORMAT.get()
            ?: SimpleDateFormat("HH:mm", Locale.US)
    }
}
