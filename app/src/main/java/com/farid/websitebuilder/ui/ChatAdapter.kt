package com.farid.websitebuilder.ui

import android.graphics.drawable.GradientDrawable
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.farid.websitebuilder.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** চ্যাটের একেকটি আইটেম: বার্তা অথবা টুল ধাপের কার্ড। */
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

    data class ToolStep(
        override val id: String,
        val title: String,
        val detail: String = "",
        val status: ToolStatus = ToolStatus.RUNNING,
    ) : ChatItem()
}

/**
 * চ্যাট তালিকার অ্যাডাপ্টার: বার্তার বাবল (ব্যবহারকারী ডানে, সহকারী বামে),
 * টুল ধাপের কার্ড, আর প্রশ্নের অপশন বোতাম।
 * অপশনে ট্যাপ করলে [onOption] দিয়ে সেই লেখাটাই উত্তর হিসেবে যায়।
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

    private fun keyOf(item: ChatItem): String =
        (if (item is ChatItem.Message) "m:" else "t:") + item.id

    fun sessionIdAt(position: Int): String =
        synchronized(items) {
            itemSessionIds.getOrElse(position) { boundSessionId }
        }

    /** Sequential stable ids: String.hashCode() is 32-bit and collides
     *  across message/tool-step ids, breaking stable-id assumptions. */
    private val stableIds = mutableMapOf<String, Long>()
    private var nextStableId = 1L

    /** Index of the newest Message (tool steps after it do not close
     *  its option question), or -1. Maintained on every mutation so
     *  bind never reads bindingAdapterPosition (NO_POSITION in
     *  pre-layout binds briefly disabled the live question). */
    private var lastMessageIndex = -1

    private fun recomputeLastMessageIndex() {
        lastMessageIndex = items.indexOfLast { it is ChatItem.Message }
    }

    private fun stableIdFor(item: ChatItem): Long {
        val key = (if (item is ChatItem.Message) "m:" else "t:") + item.id
        return stableIds.getOrPut(key) { nextStableId++ }
    }

    /** Rounded backgrounds cached per (colour, radius): binds must not
     *  allocate a fresh drawable for every bubble/chip/button. The
     *  adapter dies with the activity, so a theme recreate rebuilds it. */
    private val drawableCache = mutableMapOf<Pair<Int, Float>, GradientDrawable>()

    val isEmpty: Boolean get() = synchronized(items) { items.isEmpty() }

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long =
        synchronized(items) {
            // During submit dispatch, removed positions are old-list
            // indices: resolve those against the old list when the
            // new list cannot answer for that position (L4).
            val old = dispatchOldItems
            val current = items.getOrNull(position)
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
        return list.map { item ->
            val key = (if (item is ChatItem.Message) "m:" else "t:") +
                item.id
            when {
                item.id.isBlank() -> when (item) {
                    is ChatItem.Message ->
                        item.copy(id = UUID.randomUUID().toString())
                    is ChatItem.ToolStep ->
                        item.copy(id = UUID.randomUUID().toString())
                }
                !seen.add(key) -> {
                    var n = 2
                    var candidate = item.id + "#dup" + n
                    while (!seen.add(
                            (if (item is ChatItem.Message) "m:" else "t:") +
                                candidate
                        )
                    ) {
                        n++
                        candidate = item.id + "#dup" + n
                    }
                    when (item) {
                        is ChatItem.Message -> item.copy(id = candidate)
                        is ChatItem.ToolStep -> item.copy(id = candidate)
                    }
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
        val newItems = normalizeIds(rawItems)
        val old = synchronized(items) { items.toList() }
        val oldLastMessage = old.indexOfLast { it is ChatItem.Message }
        val newLastMessage =
            newItems.indexOfLast { it is ChatItem.Message }
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = old.size
            override fun getNewListSize(): Int = newItems.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                old[oldPos].id == newItems[newPos].id &&
                    (old[oldPos] is ChatItem.Message) ==
                    (newItems[newPos] is ChatItem.Message)
            // "Latest question" is part of the rendered content: a
            // message whose option buttons must retire (or revive)
            // counts as changed, so DiffUtil rebinds it. Without
            // this, submit() left the previous question tappable.
            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                old[oldPos] == newItems[newPos] &&
                    (oldPos == oldLastMessage) ==
                    (newPos == newLastMessage)
        }, false)
        // Pre-assign stable ids for old + new so dispatch queries
        // never mint ids mid-dispatch.
        old.forEach { stableIdFor(it) }
        newItems.forEach { stableIdFor(it) }
        synchronized(items) {
            dispatchOldItems = old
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
            val liveKeys = items.map {
                (if (it is ChatItem.Message) "m:" else "t:") + it.id
            }.toSet()
            stableIds.keys.retainAll(liveKeys)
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
                candidate = when (candidate) {
                    is ChatItem.Message -> candidate.copy(
                        id = UUID.randomUUID().toString(),
                    )
                    is ChatItem.ToolStep -> candidate.copy(
                        id = UUID.randomUUID().toString(),
                    )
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
        notifyItemInserted(items.lastIndex)
        if (item is ChatItem.Message && previousLastMessage >= 0) {
            notifyItemChanged(previousLastMessage)
        }
        return item
    }

    /** Rebind visible rows (e.g. rotation changed the bubble width). */
    fun refreshWidths() {
        assertMainThread()
        val count = synchronized(items) { items.size }
        if (count > 0) notifyItemRangeChanged(0, count)
    }

    /** Tool steps currently shown, so a same-chat reload keeps them. */
    fun toolSteps(): List<ChatItem.ToolStep> =
        synchronized(items) { items.filterIsInstance<ChatItem.ToolStep>() }

    /** একই id-র টুল ধাপ থাকলে সেটি আপডেট করে, না থাকলে নতুন যোগ করে। */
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
            synchronized(items) { items[index] = step }
            notifyItemChanged(index)
        } else {
            add(step, sessionId)
        }
    }

    /** Copy safe to take off the main thread (working panel). */
    fun snapshot(): List<ChatItem> = synchronized(items) { items.toList() }

    override fun getItemViewType(position: Int): Int =
        synchronized(items) {
            when (items.getOrNull(position)) {
                is ChatItem.ToolStep -> VIEW_TOOL_STEP
                else -> VIEW_MESSAGE
            }
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_TOOL_STEP) {
            ToolStepHolder(inflater.inflate(R.layout.item_tool_step, parent, false))
        } else {
            MessageHolder(inflater.inflate(R.layout.item_message, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val (item, isLatest) = synchronized(items) {
            items.getOrNull(position) to (position == lastMessageIndex)
        }
        val itemSession = sessionIdAt(position)
        when (item) {
            is ChatItem.Message -> (holder as MessageHolder)
                .bind(item, isLatest, itemSession)
            is ChatItem.ToolStep -> (holder as ToolStepHolder).bind(item)
            null -> Unit
        }
    }

    override fun getItemCount(): Int = synchronized(items) { items.size }

    private inner class MessageHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val root = view as LinearLayout
        private val tvRole: TextView = view.findViewById(R.id.tvRole)
        private val bubble: LinearLayout = view.findViewById(R.id.bubble)
        private val tvMessage: TextView = view.findViewById(R.id.tvMessage)
        private val tvTrainLabel: TextView = view.findViewById(R.id.tvTrainLabel)
        private val optionsContainer: LinearLayout = view.findViewById(R.id.optionsContainer)
        private val tvTime: TextView = view.findViewById(R.id.tvTime)

        fun bind(
            item: ChatItem.Message,
            isLatestMessage: Boolean,
            itemSessionId: String,
        ) {
            val ctx = itemView.context
            val isUser = item.role == ChatItem.Role.USER
            val align = if (isUser) Gravity.END else Gravity.START
            root.gravity = align
            for (child in listOf<View>(tvRole, bubble, tvTime)) {
                (child.layoutParams as? LinearLayout.LayoutParams)?.gravity = align
            }

            tvRole.text = ctx.getString(
                when (item.role) {
                    ChatItem.Role.USER -> R.string.call_you
                    ChatItem.Role.ASSISTANT -> R.string.call_assistant
                    ChatItem.Role.SYSTEM -> R.string.role_system
                    ChatItem.Role.ERROR -> R.string.role_error
                }
            )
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

    private inner class ToolStepHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val tvIcon: TextView = view.findViewById(R.id.tvToolIcon)
        private val tvTitle: TextView = view.findViewById(R.id.tvToolTitle)
        private val tvDetail: TextView = view.findViewById(R.id.tvToolDetail)
        private val tvStatus: TextView = view.findViewById(R.id.tvToolStatus)

        fun bind(item: ChatItem.ToolStep) {
            val ctx = itemView.context
            itemView.background = rounded(ctx, R.color.surface_container, radiusDp = 12f)
            tvTitle.text = item.title
            tvDetail.text = item.detail
            tvDetail.visibility = if (item.detail.isBlank()) View.GONE else View.VISIBLE
            val (icon, labelRes, color) = when (item.status) {
                ChatItem.ToolStatus.RUNNING ->
                    Triple("…", R.string.status_running, R.color.warning)
                ChatItem.ToolStatus.DONE ->
                    Triple("✓", R.string.status_done, R.color.success)
                ChatItem.ToolStatus.FAILED ->
                    Triple("✕", R.string.status_failed, R.color.error)
                ChatItem.ToolStatus.INFO -> Triple("•", 0, R.color.info)
            }
            val label =
                if (labelRes == 0) "" else itemView.context.getString(labelRes)
            tvIcon.text = icon
            tvIcon.setTextColor(ContextCompat.getColor(ctx, color))
            tvStatus.text = label
            tvStatus.setTextColor(ContextCompat.getColor(ctx, color))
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
        const val VIEW_MESSAGE = 1
        const val VIEW_TOOL_STEP = 2

        // SimpleDateFormat is not thread-safe; never share one instance.
        private val TIME_FORMAT = ThreadLocal.withInitial {
            SimpleDateFormat("HH:mm", Locale.US)
        }

        fun timeFormat(): SimpleDateFormat = TIME_FORMAT.get()
            ?: SimpleDateFormat("HH:mm", Locale.US)
    }
}
