package com.farid.websitebuilder.ui

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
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
    ) : ChatItem() {
        val hasExpandable: Boolean
            get() = detail.isNotBlank() || argumentsSummary.isNotBlank() ||
                resultSummary.isNotBlank() || errorSummary.isNotBlank()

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
 * thinking rows are work activity: hidden from chat by default
 * and visible only in the working panel (assistant avatar /
 * header tap). Messages — user, assistant, system, error —
 * always render. Pure, so the policy is unit-testable without
 * Android views.
 */
object ChatActivityVisibility {
    /** Default: no tool/thinking rows in the chat transcript. */
    const val SHOW_TOOL_ACTIVITY_IN_CHAT_DEFAULT: Boolean = false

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
 * Tool activity is NOT part of the transcript by default
 * ([ChatActivityVisibility]): [ChatItem.ToolStep] /
 * [ChatItem.Thinking] rows are kept in the adapter's full store
 * (so [toolSteps] / [thinkingSteps] / [snapshot] still feed the
 * working panel and the pinned-feed snapshot) but never render
 * in chat unless the host explicitly sets
 * [showToolActivityInChat]. The only in-chat work presence is
 * the assistant avatar + working chip on the live bubble;
 * tapping the avatar/header ([onAvatarClick]) opens the full
 * is-working panel, which is where the work is visible.
 * Host wiring: [setAssistantState] on working changes,
 * [showWorking]/[updateWorking]/[hideWorking] (or [upsertThinking]
 * with explicit ids) on turn events, [onAvatarClick] to open the
 * panel. Existing submit/add/upsertToolStep callers keep working
 * unchanged — their activity rows simply stop rendering here.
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

    private val items = mutableListOf<ChatItem>()
    /** Session each item belongs to, parallel to [items]: an option
     *  captures its OWN item's session at bind, so a rebind during
     *  the post-switch load window cannot rebind the previous
     *  chat's question to the new chat (H2). */
    private val itemSessionIds = mutableListOf<String>()
    /** Keys ("m:"/"t:" + id) currently in [items], for O(1) add. */
    private val itemKeys = mutableSetOf<String>()
    /** Old list while a submit dispatch runs (stable-id queries
     *  for removed positions resolve against it, L4). */
    private var dispatchOldItems: List<ChatItem>? = null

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

    /**
     * Render tool/thinking rows in the transcript. Default false:
     * work activity lives only in the working panel. Setting it
     * re-renders the whole visible projection.
     */
    var showToolActivityInChat: Boolean =
        ChatActivityVisibility.SHOW_TOOL_ACTIVITY_IN_CHAT_DEFAULT
        set(value) {
            if (field == value) return
            field = value
            assertMainThread()
            recomputeLastMessageIndex()
            notifyDataSetChanged()
        }

    /** True when [item] renders in chat under the current policy. */
    private fun isVisibleInChat(item: ChatItem): Boolean =
        ChatActivityVisibility.isVisibleInChat(
            item, showToolActivityInChat,
        )

    /** The rendered projection of the full store, in order. */
    private fun visibleItemsLocked(): List<ChatItem> =
        items.filter { isVisibleInChat(it) }

    /** Visible index of the store row at [storeIndex], or -1. */
    private fun visibleIndexOfStore(storeIndex: Int): Int {
        if (storeIndex < 0) return -1
        var visible = -1
        for (index in 0..storeIndex) {
            val item = items.getOrNull(index) ?: return -1
            if (isVisibleInChat(item)) visible++
        }
        return if (items.getOrNull(storeIndex)
                ?.let { isVisibleInChat(it) } == true
        ) {
            visible
        } else {
            -1
        }
    }

    /**
     * Hidden activity changed: the only in-chat trace is the
     * working chip on the latest bubble, so rebind that one row.
     * Without this the chip never appeared/disappeared until the
     * next message landed (tool rows themselves do not render).
     */
    private fun notifyWorkingChipRow() {
        if (showToolActivityInChat) return
        val index = lastMessageIndex
        if (index >= 0) notifyItemChanged(index)
    }

    /** Bumped by [refreshAvatars] so holders reload the photo. */
    private var avatarGeneration: Int = 0

    /** Expanded tool/thinking row ids; survives rebind/recycle. */
    private val expandedIds = mutableSetOf<String>()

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
            return
        }
        assistantName = name
        isWorking = working
        workingLabel = label
        // Visible indices only: hidden activity rows have no
        // holder to rebind (the working chip lives on bubbles).
        val changed = synchronized(items) {
            visibleItemsLocked().mapIndexedNotNull { index, item ->
                index.takeIf {
                    item !is ChatItem.Message ||
                        item.role == ChatItem.Role.ASSISTANT ||
                        item.role == ChatItem.Role.ERROR
                }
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
        items.any { item ->
            (item is ChatItem.ToolStep &&
                item.status == ChatItem.ToolStatus.RUNNING &&
                !item.cancelled) ||
                (item is ChatItem.Thinking && item.isRunning)
        }
    }

    /** Reload avatar photos in visible rows (picker changed it). */
    fun refreshAvatars() {
        assertMainThread()
        avatarGeneration++
        val count = synchronized(items) { visibleItemsLocked().size }
        if (count > 0) notifyItemRangeChanged(0, count)
    }

    private fun keyOf(item: ChatItem): String = when (item) {
        is ChatItem.Message -> "m:" + item.id
        is ChatItem.ToolStep -> "t:" + item.id
        is ChatItem.Thinking -> "k:" + item.id
    }

    /** Session of the VISIBLE row at [position] (adapter index). */
    fun sessionIdAt(position: Int): String =
        synchronized(items) {
            var visible = -1
            var found: String? = null
            for (index in items.indices) {
                if (!isVisibleInChat(items[index])) continue
                visible++
                if (visible == position) {
                    found = itemSessionIds.getOrNull(index)
                    break
                }
            }
            found ?: boundSessionId
        }

    /** Sequential stable ids: String.hashCode() is 32-bit and collides
     *  across message/tool-step ids, breaking stable-id assumptions. */
    private val stableIds = mutableMapOf<String, Long>()
    private var nextStableId = 1L

    /** VISIBLE index of the newest Message (hidden tool steps
     *  after it do not close its option question), or -1.
     *  Maintained on every mutation so bind never reads
     *  bindingAdapterPosition (NO_POSITION in pre-layout binds
     *  briefly disabled the live question). */
    private var lastMessageIndex = -1

    private fun recomputeLastMessageIndex() {
        lastMessageIndex = visibleItemsLocked()
            .indexOfLast { it is ChatItem.Message }
    }

    private fun stableIdFor(item: ChatItem): Long =
        stableIds.getOrPut(keyOf(item)) { nextStableId++ }

    /** Rounded backgrounds cached per (colour, radius): binds must not
     *  allocate a fresh drawable for every bubble/chip/button. The
     *  adapter dies with the activity, so a theme recreate rebuilds it. */
    private val drawableCache = mutableMapOf<Pair<Int, Float>, GradientDrawable>()

    /** True when nothing renders in chat (activity-only = empty). */
    val isEmpty: Boolean
        get() = synchronized(items) { visibleItemsLocked().isEmpty() }

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long =
        synchronized(items) {
            // During submit dispatch, removed positions are old
            // VISIBLE-list indices: resolve those against the old
            // visible list when the new one cannot answer for
            // that position (L4).
            val old = dispatchOldItems
            val current = visibleItemsLocked().getOrNull(position)
            when {
                current != null &&
                    (old == null || old.getOrNull(position) == current ||
                        keyOf(current) in
                        old.map { keyOf(it) }.toSet()) ->
                    stableIdFor(current)
                old?.getOrNull(position) != null ->
                    stableIdFor(old[position])
                current != null -> stableIdFor(current)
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
        // Full store keeps activity rows for the working panel;
        // DiffUtil only ever sees the visible projection, so a
        // submit full of tool steps renders as messages only.
        val newItems = normalizeIds(rawItems)
        val old = synchronized(items) { items.toList() }
        val oldVisible = old.filter { isVisibleInChat(it) }
        val newVisible = newItems.filter { isVisibleInChat(it) }
        val oldLastMessage =
            oldVisible.indexOfLast { it is ChatItem.Message }
        val newLastMessage =
            newVisible.indexOfLast { it is ChatItem.Message }
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldVisible.size
            override fun getNewListSize(): Int = newVisible.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                keyOf(oldVisible[oldPos]) == keyOf(newVisible[newPos])
            // "Latest question" is part of the rendered content: a
            // message whose option buttons must retire (or revive)
            // counts as changed, so DiffUtil rebinds it. Without
            // this, submit() left the previous question tappable.
            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                oldVisible[oldPos] == newVisible[newPos] &&
                    (oldPos == oldLastMessage) ==
                    (newPos == newLastMessage)
        }, false)
        // Pre-assign stable ids for old + new so dispatch queries
        // never mint ids mid-dispatch.
        old.forEach { stableIdFor(it) }
        newItems.forEach { stableIdFor(it) }
        synchronized(items) {
            dispatchOldItems = oldVisible
            items.clear()
            items.addAll(newItems)
            itemSessionIds.clear()
            repeat(newItems.size) { itemSessionIds.add(sessionId) }
            itemKeys.clear()
            newItems.forEach { itemKeys.add(keyOf(it)) }
            recomputeLastMessageIndex()
        }
        try {
            diff.dispatchUpdatesTo(this)
        } finally {
            synchronized(items) { dispatchOldItems = null }
        }
        // Prune stable ids only AFTER dispatch: RecyclerView queries
        // removed positions during dispatch and must still resolve
        // them against the old mapping.
        synchronized(items) {
            val liveKeys = items.map { keyOf(it) }.toSet()
            stableIds.keys.retainAll(liveKeys)
            expandedIds.retainAll(items.map { keyOf(it) }.toSet())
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
        synchronized(items) {
            items.add(item)
            itemSessionIds.add(sessionId)
            itemKeys.add(keyOf(item))
            recomputeLastMessageIndex()
        }
        // Hidden activity rows insert into the store only; the
        // transcript (and its scroll position) does not move.
        val visibleIndex = visibleIndexOfStore(items.lastIndex)
        if (visibleIndex >= 0) {
            notifyItemInserted(visibleIndex)
        } else {
            notifyWorkingChipRow()
        }
        if (item is ChatItem.Message && previousLastMessage >= 0) {
            notifyItemChanged(previousLastMessage)
        }
        return item
    }

    /** Rebind visible rows (e.g. rotation changed the bubble width). */
    fun refreshWidths() {
        assertMainThread()
        val count = synchronized(items) { visibleItemsLocked().size }
        if (count > 0) notifyItemRangeChanged(0, count)
    }

    /** Tool steps in the store (panel/feed), shown or not. */
    fun toolSteps(): List<ChatItem.ToolStep> =
        synchronized(items) { items.filterIsInstance<ChatItem.ToolStep>() }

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
            // Failed rows open themselves once, on the transition,
            // so the error/result is never hidden behind a chevron.
            if (merged.status == ChatItem.ToolStatus.FAILED &&
                old.status != ChatItem.ToolStatus.FAILED &&
                merged.hasExpandable
            ) {
                expandedIds.add("t:" + merged.id)
            }
            synchronized(items) { items[index] = merged }
            val visible = visibleIndexOfStore(index)
            if (visible >= 0) {
                notifyItemChanged(visible)
            } else {
                notifyWorkingChipRow()
            }
        } else {
            if (step.status == ChatItem.ToolStatus.FAILED &&
                step.hasExpandable
            ) {
                expandedIds.add("t:" + step.id)
            }
            add(step, sessionId)
        }
    }

    private fun mergeToolStep(
        old: ChatItem.ToolStep,
        new: ChatItem.ToolStep,
    ): ChatItem.ToolStep = new.copy(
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
            ?: if (new.status == ChatItem.ToolStatus.RUNNING) {
                null
            } else {
                old.finishedAtMs
            },
        agentLabel = new.agentLabel.ifBlank { old.agentLabel },
        trainsOnPrompts = new.trainsOnPrompts || old.trainsOnPrompts,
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
                label = thinking.label.ifBlank { old.label },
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
            if (merged.failed && !old.failed && merged.hasExpandable) {
                expandedIds.add("k:" + merged.id)
            }
            synchronized(items) { items[index] = merged }
            val visible = visibleIndexOfStore(index)
            if (visible >= 0) {
                notifyItemChanged(visible)
            } else {
                notifyWorkingChipRow()
            }
        } else {
            add(thinking, sessionId)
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

    /** Remove a thinking row (turn ended, bubble replaced it). */
    fun removeThinking(id: String) {
        assertMainThread()
        val index = synchronized(items) {
            val found = items.indexOfFirst {
                it is ChatItem.Thinking && it.id == id
            }
            val visible = visibleIndexOfStore(found)
            if (found >= 0) {
                items.removeAt(found)
                itemSessionIds.removeAt(found)
                itemKeys.remove("k:$id")
                expandedIds.remove("k:$id")
                recomputeLastMessageIndex()
            }
            visible
        }
        if (index >= 0) {
            notifyItemRemoved(index)
        } else {
            notifyWorkingChipRow()
        }
    }

    /**
     * Show/update the single per-chat working row. Call on prompt
     * send / TURN_STARTED and on every status/model/thinking event;
     * [hideWorking] on done/error. Re-showing after a finish starts
     * a fresh timer; updating while running keeps the original
     * start so elapsed covers the whole turn.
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
        if (existing != null && existing.isRunning &&
            label.ifBlank { existing.label } == existing.label &&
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
            removeThinking(id)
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
     * End the working row. [keepRow] leaves a finished
     * "Thought for …" row (with summary) in the store for the
     * working panel (it still does not render in chat by
     * default); otherwise the row is removed as the answer
     * bubble lands.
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
     * Full store copy, activity rows included, safe to take off
     * the main thread. This is the working panel's source
     * (liveToolSteps) — hidden from chat does not mean gone.
     */
    fun snapshot(): List<ChatItem> = synchronized(items) { items.toList() }

    /** Only what renders in chat right now (messages by default). */
    fun visibleSnapshot(): List<ChatItem> =
        synchronized(items) { visibleItemsLocked() }

    override fun getItemViewType(position: Int): Int =
        synchronized(items) {
            when (visibleItemsLocked().getOrNull(position)) {
                is ChatItem.ToolStep -> VIEW_TOOL_STEP
                is ChatItem.Thinking -> VIEW_THINKING
                else -> VIEW_MESSAGE
            }
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            VIEW_TOOL_STEP -> ToolStepHolder(
                inflater.inflate(R.layout.item_tool_step, parent, false),
            )
            // Built in code: this slice adds no layout resource.
            VIEW_THINKING -> ThinkingHolder(thinkingRowView(parent))
            else -> MessageHolder(
                inflater.inflate(R.layout.item_message, parent, false),
            )
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        (holder as? ToolStepHolder)?.stopTicker()
        (holder as? ThinkingHolder)?.stopTicker()
        super.onViewRecycled(holder)
    }

    override fun onViewDetachedFromWindow(holder: RecyclerView.ViewHolder) {
        (holder as? ToolStepHolder)?.stopTicker()
        (holder as? ThinkingHolder)?.stopTicker()
        super.onViewDetachedFromWindow(holder)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val (item, isLatest) = synchronized(items) {
            visibleItemsLocked().getOrNull(position) to
                (position == lastMessageIndex)
        }
        val itemSession = sessionIdAt(position)
        when (item) {
            is ChatItem.Message -> (holder as MessageHolder)
                .bind(item, isLatest, itemSession)
            is ChatItem.ToolStep -> (holder as ToolStepHolder).bind(item)
            is ChatItem.Thinking -> (holder as ThinkingHolder).bind(item)
            null -> Unit
        }
    }

    override fun getItemCount(): Int =
        synchronized(items) { visibleItemsLocked().size }

    private inner class MessageHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val root = view as LinearLayout
        private val tvRole: TextView = view.findViewById(R.id.tvRole)
        private val bubble: LinearLayout = view.findViewById(R.id.bubble)
        private val tvMessage: TextView = view.findViewById(R.id.tvMessage)
        private val tvTrainLabel: TextView = view.findViewById(R.id.tvTrainLabel)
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
            avatarView = AvatarView(ctx).apply {
                showStatusDot = true
                contentDescription =
                    "Assistant — tap to see what it is doing"
                isClickable = true
                isFocusable = true
                setOnClickListener { onAvatarClick?.invoke() }
                layoutParams = LinearLayout.LayoutParams(
                    dp(ctx, 28), dp(ctx, 28),
                ).apply { marginEnd = dp(ctx, 8) }
            }
            workingChip = TextView(ctx).apply {
                textSize = 11f
                setTextColor(ContextCompat.getColor(ctx, R.color.success))
                setPadding(dp(ctx, 8), dp(ctx, 2), dp(ctx, 8), dp(ctx, 2))
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(ctx, 8) }
            }
            root.removeView(tvRole)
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
            // panel — the only place tool activity is visible.
            // Cleared on user/system rows so a recycled holder
            // never opens the panel from the wrong bubble.
            headerRow.isClickable = showAvatar
            headerRow.isFocusable = showAvatar
            headerRow.contentDescription = if (showAvatar) {
                "Assistant — tap to see what it is doing"
            } else {
                null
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
                workingChip.text = "● " + workingLabel.ifBlank {
                    ctx.getString(R.string.agent_working)
                }
                workingChip.background =
                    rounded(ctx, R.color.success_container, radiusDp = 10f)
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
            bubble.background = rounded(ctx, bubbleColor, radiusDp = 16f)
            tvMessage.setTextColor(ContextCompat.getColor(ctx, textColor))
            // 360px স্ক্রিনে বাবল যেন পুরো প্রস্থ না নেয়।
            tvMessage.maxWidth = (ctx.resources.displayMetrics.widthPixels * 0.78f).toInt()
            tvTrainLabel.maxWidth = tvMessage.maxWidth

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
                        textSize = 13f
                        isAllCaps = false
                        isEnabled = isLatest
                        alpha = if (isLatest) 1f else 0.45f
                        minHeight = dp(ctx, 48)
                        maxWidth = (ctx.resources.displayMetrics.widthPixels * 0.78f).toInt()
                        setTextColor(ContextCompat.getColor(ctx, R.color.on_primary_container))
                        background = rounded(ctx, R.color.primary_container, radiusDp = 12f)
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

    /**
     * Tool card: spinner while running, ✓/✕/⊘/• otherwise, raw tool
     * name under the title, elapsed/duration on the right, and
     * tap-to-expand Arguments / Result / Error sections (selectable,
     * scrubbed, capped). Extra views are built in code so this
     * slice needs no layout edit.
     */
    private inner class ToolStepHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val root = view as LinearLayout
        private val tvIcon: TextView = view.findViewById(R.id.tvToolIcon)
        private val tvTitle: TextView = view.findViewById(R.id.tvToolTitle)
        private val tvDetail: TextView = view.findViewById(R.id.tvToolDetail)
        private val tvStatus: TextView = view.findViewById(R.id.tvToolStatus)
        private val spinner: ProgressBar
        private val tvToolName: TextView
        private val sectionsView: TextView
        private val chronometer: Chronometer
        private val chevronView: TextView

        init {
            val ctx = view.context
            val column = root.getChildAt(1) as LinearLayout
            // Spinner over the icon slot while running.
            spinner = ProgressBar(ctx).apply {
                isIndeterminate = true
                visibility = View.GONE
            }
            root.removeView(tvIcon)
            tvIcon.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            val iconFrame = FrameLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(dp(ctx, 26), dp(ctx, 26))
                addView(tvIcon)
                addView(
                    spinner,
                    FrameLayout.LayoutParams(
                        dp(ctx, 18), dp(ctx, 18), Gravity.CENTER,
                    ),
                )
            }
            root.addView(iconFrame, 0)

            tvToolName = TextView(ctx).apply {
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setTextColor(ContextCompat.getColor(ctx, R.color.text_hint))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                visibility = View.GONE
            }
            column.addView(tvToolName, 1)

            sectionsView = TextView(ctx).apply {
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextColor(
                    ContextCompat.getColor(ctx, R.color.text_secondary),
                )
                setTextIsSelectable(true)
                setLineSpacing(0f, 1.15f)
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(ctx, 6) }
            }
            column.addView(sectionsView)

            // Right column: status + elapsed/duration.
            root.removeView(tvStatus)
            tvStatus.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            chronometer = Chronometer(ctx).apply {
                textSize = 11f
                gravity = Gravity.END
                setTextColor(ContextCompat.getColor(ctx, R.color.text_hint))
                visibility = View.GONE
            }
            val rightColumn = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.END
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(ctx, 8) }
                addView(tvStatus)
                addView(chronometer)
            }
            root.addView(rightColumn)

            chevronView = TextView(ctx).apply {
                text = "▸"
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(ctx, R.color.text_hint))
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    dp(ctx, 22), LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            }
            root.addView(chevronView)
        }

        fun stopTicker() {
            chronometer.stop()
        }

        fun bind(item: ChatItem.ToolStep) {
            val ctx = itemView.context
            root.background = rounded(ctx, R.color.surface_container, radiusDp = 12f)
            val expanded = ("t:" + item.id) in expandedIds
            tvTitle.text = scrubActivityText(item.title)
            tvTitle.maxLines = if (expanded) 4 else 2
            val showToolName = item.toolName.isNotBlank() &&
                !item.title.contains(item.toolName)
            tvToolName.text = listOfNotNull(
                item.agentLabel.takeIf { it.isNotBlank() },
                item.toolName.takeIf { showToolName },
                if (item.trainsOnPrompts) {
                    ActivityStep.TRAINS_LABEL_BN
                } else {
                    null
                },
            ).joinToString(" • ")
            tvToolName.visibility =
                if (tvToolName.text.isNullOrBlank()) View.GONE else View.VISIBLE

            // Collapsed preview = legacy detail (or error) up to
            // 3 lines; expanded replaces it with full sections.
            val preview = item.errorSummary.ifBlank { item.detail }
            tvDetail.text = scrubActivityText(preview)
            tvDetail.visibility = if (!expanded && preview.isNotBlank()) {
                View.VISIBLE
            } else {
                View.GONE
            }
            val sections = activitySectionsText(
                listOf(
                    "Arguments" to item.argumentsSummary,
                    "Result" to item.resultSummary,
                    "Error" to item.errorSummary,
                    (if (item.status == ChatItem.ToolStatus.FAILED &&
                        item.errorSummary.isBlank()
                    ) {
                        "Error"
                    } else {
                        "Detail"
                    }) to item.detail.takeIf {
                        // Avoid repeating detail when it is the error
                        // already shown above, or identical to result.
                        it.isNotBlank() && it != item.errorSummary &&
                            it != item.resultSummary
                    }.orEmpty(),
                ),
                maxCharsPerSection = 4_000,
            )
            sectionsView.text = sections
            sectionsView.visibility =
                if (expanded && sections.isNotBlank()) View.VISIBLE else View.GONE

            val (icon, label, color) = when {
                item.cancelled -> Triple("⊘", "Cancelled", R.color.warning)
                item.status == ChatItem.ToolStatus.RUNNING -> Triple(
                    "",
                    ctx.getString(R.string.status_running),
                    R.color.info,
                )
                item.status == ChatItem.ToolStatus.DONE -> Triple(
                    "✓",
                    ctx.getString(R.string.status_done),
                    R.color.success,
                )
                item.status == ChatItem.ToolStatus.FAILED -> Triple(
                    "✕",
                    ctx.getString(R.string.status_failed),
                    R.color.error,
                )
                else -> Triple("•", "", R.color.info)
            }
            val running = !item.cancelled &&
                item.status == ChatItem.ToolStatus.RUNNING
            spinner.visibility = if (running) View.VISIBLE else View.GONE
            spinner.indeterminateTintList = ColorStateList.valueOf(
                ContextCompat.getColor(ctx, color),
            )
            tvIcon.visibility = if (running) View.GONE else View.VISIBLE
            tvIcon.text = icon
            tvIcon.setTextColor(ContextCompat.getColor(ctx, color))
            tvStatus.text = label
            tvStatus.setTextColor(ContextCompat.getColor(ctx, color))

            bindElapsed(item, running)

            chevronView.visibility =
                if (item.hasExpandable) View.VISIBLE else View.GONE
            chevronView.text = if (expanded) "▾" else "▸"
            root.isClickable = item.hasExpandable
            root.isFocusable = item.hasExpandable
            root.minimumHeight = if (item.hasExpandable) dp(ctx, 48) else 0
            root.setOnClickListener(
                if (item.hasExpandable) {
                    View.OnClickListener {
                        val key = "t:" + item.id
                        if (key in expandedIds) {
                            expandedIds.remove(key)
                        } else {
                            expandedIds.add(key)
                        }
                        val pos = bindingAdapterPosition
                        if (pos != RecyclerView.NO_POSITION) {
                            notifyItemChanged(pos)
                        }
                    }
                } else {
                    null
                },
            )
            root.contentDescription = buildString {
                append(item.title).append(", ").append(label.ifBlank { "Info" })
                item.elapsedMs(System.currentTimeMillis())?.let {
                    append(", ").append(formatElapsed(it))
                }
                if (item.hasExpandable) {
                    append(
                        if (expanded) {
                            ", details expanded"
                        } else {
                            ", tap to see arguments and result"
                        },
                    )
                }
            }
        }

        private fun bindElapsed(item: ChatItem.ToolStep, running: Boolean) {
            val started = item.startedAtMs
            chronometer.stop()
            when {
                started == null -> chronometer.visibility = View.GONE
                running -> {
                    chronometer.visibility = View.VISIBLE
                    chronometer.base = SystemClock.elapsedRealtime() -
                        (System.currentTimeMillis() - started)
                            .coerceAtLeast(0L)
                    chronometer.start()
                }
                item.finishedAtMs != null -> {
                    chronometer.visibility = View.VISIBLE
                    chronometer.text = formatElapsed(
                        (item.finishedAtMs - started).coerceAtLeast(0L),
                    )
                }
                else -> chronometer.visibility = View.GONE
            }
        }
    }

    /** Programmatic thinking-row view (no layout resource needed). */
    private fun thinkingRowView(parent: ViewGroup): View {
        val ctx = parent.context
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 10), dp(ctx, 8), dp(ctx, 10), dp(ctx, 8))
            layoutParams = RecyclerView.LayoutParams(
                RecyclerView.LayoutParams.MATCH_PARENT,
                RecyclerView.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = dp(ctx, 12)
                marginEnd = dp(ctx, 12)
                topMargin = dp(ctx, 3)
                bottomMargin = dp(ctx, 3)
            }
        }
    }

    /**
     * Thinking row: avatar + name + "is working", spinner, phase /
     * model label, ticking elapsed, and the provider thinking
     * summary (2-line preview, tap to expand full selectable text)
     * where the provider gives one.
     */
    private inner class ThinkingHolder(view: View) :
        RecyclerView.ViewHolder(view) {
        private val root = view as LinearLayout
        private val avatarView: AvatarView
        private val nameRow: LinearLayout
        private val nameView: TextView
        private val workingChip: TextView
        private val labelView: TextView
        private val summaryView: TextView
        private val errorView: TextView
        private val spinner: ProgressBar
        private val iconView: TextView
        private val chronometer: Chronometer
        private val chevronView: TextView
        private var boundAvatarGeneration: Int = -1

        init {
            val ctx = view.context
            avatarView = AvatarView(ctx).apply {
                showStatusDot = true
                contentDescription =
                    "Assistant — tap to see what it is doing"
                isClickable = true
                isFocusable = true
                setOnClickListener { onAvatarClick?.invoke() }
                layoutParams = LinearLayout.LayoutParams(
                    dp(ctx, 36), dp(ctx, 36),
                ).apply { marginEnd = dp(ctx, 10) }
            }
            root.addView(avatarView)

            val column = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                )
            }
            nameRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                // Avatar + name + working chip header opens the
                // is-working panel, like an assistant bubble
                // header; the rest of the row expands the summary.
                isClickable = true
                isFocusable = true
                contentDescription =
                    "Assistant — tap to see what it is doing"
                setOnClickListener { onAvatarClick?.invoke() }
            }
            nameView = TextView(ctx).apply {
                textSize = 13f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(
                    ContextCompat.getColor(ctx, R.color.text_primary),
                )
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            workingChip = TextView(ctx).apply {
                textSize = 11f
                setTextColor(ContextCompat.getColor(ctx, R.color.success))
                setPadding(dp(ctx, 8), dp(ctx, 2), dp(ctx, 8), dp(ctx, 2))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(ctx, 8) }
            }
            nameRow.addView(nameView)
            nameRow.addView(workingChip)
            column.addView(nameRow)

            labelView = TextView(ctx).apply {
                textSize = 13f
                setTextColor(
                    ContextCompat.getColor(ctx, R.color.text_secondary),
                )
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(ctx, 2), 0, 0)
            }
            column.addView(labelView)

            summaryView = TextView(ctx).apply {
                textSize = 12f
                setTextColor(
                    ContextCompat.getColor(ctx, R.color.text_secondary),
                )
                setTextIsSelectable(true)
                setLineSpacing(0f, 1.15f)
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(ctx, 4) }
            }
            column.addView(summaryView)

            errorView = TextView(ctx).apply {
                textSize = 12f
                setTextColor(ContextCompat.getColor(ctx, R.color.error))
                setTextIsSelectable(true)
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(ctx, 4) }
            }
            column.addView(errorView)
            root.addView(column)

            val rightColumn = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(ctx, 8) }
            }
            spinner = ProgressBar(ctx).apply {
                isIndeterminate = true
                layoutParams = LinearLayout.LayoutParams(
                    dp(ctx, 20), dp(ctx, 20),
                )
            }
            iconView = TextView(ctx).apply {
                textSize = 15f
                gravity = Gravity.CENTER
                setTypeface(typeface, Typeface.BOLD)
                visibility = View.GONE
            }
            chronometer = Chronometer(ctx).apply {
                textSize = 11f
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(ctx, R.color.text_hint))
                visibility = View.GONE
            }
            chevronView = TextView(ctx).apply {
                text = "▸"
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(ctx, R.color.text_hint))
                visibility = View.GONE
            }
            rightColumn.addView(spinner)
            rightColumn.addView(iconView)
            rightColumn.addView(chronometer)
            rightColumn.addView(chevronView)
            root.addView(rightColumn)
        }

        fun stopTicker() {
            chronometer.stop()
        }

        fun bind(item: ChatItem.Thinking) {
            val ctx = itemView.context
            val expanded = ("k:" + item.id) in expandedIds
            root.background = rounded(
                ctx,
                if (item.isRunning) {
                    R.color.info_container
                } else {
                    R.color.surface_container
                },
                radiusDp = 12f,
            )
            val effectiveName = assistantName.ifBlank {
                AvatarStore.assistantDisplayName(ctx)
            }
            if (boundAvatarGeneration != avatarGeneration) {
                boundAvatarGeneration = avatarGeneration
                avatarView.refresh(effectiveName)
            } else {
                avatarView.avatarName = effectiveName
            }
            avatarView.isWorking = item.isRunning
            nameView.text = effectiveName.ifBlank {
                item.agentLabel.ifBlank {
                    ctx.getString(R.string.call_assistant)
                }
            }
            workingChip.visibility =
                if (item.isRunning) View.VISIBLE else View.GONE
            if (item.isRunning) {
                workingChip.text = "● is working"
                workingChip.background =
                    rounded(ctx, R.color.success_container, radiusDp = 10f)
            }

            val elapsed = item.elapsedMs(System.currentTimeMillis())
            val phaseLabel = when {
                item.cancelled -> "Cancelled"
                item.failed -> "Something went wrong"
                item.isRunning -> item.label.ifBlank { item.phase.label }
                    .let { label ->
                        // Default label follows the phase so a
                        // waiting/streaming row never says Thinking.
                        if (label == ChatItem.ThinkingPhase.THINKING.label &&
                            item.phase != ChatItem.ThinkingPhase.THINKING
                        ) {
                            item.phase.label
                        } else {
                            label
                        }
                    }
                elapsed != null && (item.label.isBlank() ||
                    item.label == ChatItem.ThinkingPhase.THINKING.label) ->
                    "Thought for " + formatElapsed(elapsed)
                else -> item.label
            }
            labelView.text = listOfNotNull(
                phaseLabel,
                item.modelLabel.takeIf { it.isNotBlank() },
                if (item.trainsOnPrompts) {
                    ActivityStep.TRAINS_LABEL_BN
                } else {
                    null
                },
            ).joinToString(" • ")

            val summary = ActivityStep.capText(
                scrubActivityText(item.summary.trim()),
                6_000,
            )
            summaryView.text = summary
            summaryView.visibility =
                if (summary.isNotBlank()) View.VISIBLE else View.GONE
            summaryView.maxLines = if (expanded) Int.MAX_VALUE else 2
            summaryView.ellipsize =
                if (expanded) null else TextUtils.TruncateAt.END

            errorView.text = scrubActivityText(item.errorSummary)
            errorView.visibility =
                if (item.errorSummary.isNotBlank()) View.VISIBLE else View.GONE

            val statusColor = when {
                item.failed -> R.color.error
                item.cancelled -> R.color.warning
                item.isRunning -> R.color.info
                else -> R.color.success
            }
            spinner.visibility =
                if (item.isRunning) View.VISIBLE else View.GONE
            spinner.indeterminateTintList = ColorStateList.valueOf(
                ContextCompat.getColor(ctx, statusColor),
            )
            iconView.visibility =
                if (item.isRunning) View.GONE else View.VISIBLE
            iconView.text = when {
                item.failed -> "✕"
                item.cancelled -> "⊘"
                else -> "✓"
            }
            iconView.setTextColor(ContextCompat.getColor(ctx, statusColor))

            chronometer.stop()
            val started = item.startedAtMs
            when {
                started == null -> chronometer.visibility = View.GONE
                item.isRunning -> {
                    chronometer.visibility = View.VISIBLE
                    chronometer.base = SystemClock.elapsedRealtime() -
                        (System.currentTimeMillis() - started)
                            .coerceAtLeast(0L)
                    chronometer.start()
                }
                elapsed != null -> {
                    chronometer.visibility = View.VISIBLE
                    chronometer.text = formatElapsed(elapsed)
                }
                else -> chronometer.visibility = View.GONE
            }

            val expandable = summary.length > 140 ||
                summary.contains('\n')
            chevronView.visibility =
                if (expandable) View.VISIBLE else View.GONE
            chevronView.text = if (expanded) "▾" else "▸"
            root.isClickable = expandable
            root.isFocusable = expandable
            root.minimumHeight = if (expandable) dp(ctx, 48) else 0
            root.setOnClickListener(
                if (expandable) {
                    View.OnClickListener {
                        val key = "k:" + item.id
                        if (key in expandedIds) {
                            expandedIds.remove(key)
                        } else {
                            expandedIds.add(key)
                        }
                        val pos = bindingAdapterPosition
                        if (pos != RecyclerView.NO_POSITION) {
                            notifyItemChanged(pos)
                        }
                    }
                } else {
                    null
                },
            )
            root.contentDescription = buildString {
                append(nameView.text)
                if (item.isRunning) append(" is working")
                append(", ").append(labelView.text)
                if (expandable) {
                    append(
                        if (expanded) {
                            ", thinking summary expanded"
                        } else {
                            ", tap to see thinking summary"
                        },
                    )
                }
            }
        }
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
        const val VIEW_TOOL_STEP = 2
        const val VIEW_THINKING = 3

        // SimpleDateFormat is not thread-safe; never share one instance.
        private val TIME_FORMAT = ThreadLocal.withInitial {
            SimpleDateFormat("HH:mm", Locale.US)
        }

        fun timeFormat(): SimpleDateFormat = TIME_FORMAT.get()
            ?: SimpleDateFormat("HH:mm", Locale.US)
    }
}
