package com.farid.websitebuilder.ui

import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.farid.websitebuilder.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
    private val onOption: (String) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val items = mutableListOf<ChatItem>()

    val isEmpty: Boolean get() = items.isEmpty()

    fun submit(newItems: List<ChatItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    fun add(item: ChatItem) {
        items.add(item)
        notifyItemInserted(items.lastIndex)
    }

    /** একই id-র টুল ধাপ থাকলে সেটি আপডেট করে, না থাকলে নতুন যোগ করে। */
    fun upsertToolStep(step: ChatItem.ToolStep) {
        // Only a ToolStep may be replaced: replacing a Message would
        // change the view type under a recycled MessageHolder (cast crash).
        val index = items.indexOfFirst { it is ChatItem.ToolStep && it.id == step.id }
        if (index >= 0) {
            items[index] = step
            notifyItemChanged(index)
        } else {
            add(step)
        }
    }

    fun snapshot(): List<ChatItem> = items.toList()

    override fun getItemViewType(position: Int): Int = when (items[position]) {
        is ChatItem.Message -> VIEW_MESSAGE
        is ChatItem.ToolStep -> VIEW_TOOL_STEP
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
        when (val item = items[position]) {
            is ChatItem.Message -> (holder as MessageHolder).bind(item)
            is ChatItem.ToolStep -> (holder as ToolStepHolder).bind(item)
        }
    }

    override fun getItemCount(): Int = items.size

    private inner class MessageHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val root = view as LinearLayout
        private val tvRole: TextView = view.findViewById(R.id.tvRole)
        private val bubble: LinearLayout = view.findViewById(R.id.bubble)
        private val tvMessage: TextView = view.findViewById(R.id.tvMessage)
        private val tvTrainLabel: TextView = view.findViewById(R.id.tvTrainLabel)
        private val optionsContainer: LinearLayout = view.findViewById(R.id.optionsContainer)
        private val tvTime: TextView = view.findViewById(R.id.tvTime)

        fun bind(item: ChatItem.Message) {
            val ctx = itemView.context
            val isUser = item.role == ChatItem.Role.USER
            val align = if (isUser) Gravity.END else Gravity.START
            root.gravity = align
            for (child in listOf<View>(tvRole, bubble, tvTime)) {
                (child.layoutParams as? LinearLayout.LayoutParams)?.gravity = align
            }

            tvRole.text = when (item.role) {
                ChatItem.Role.USER -> "আপনি"
                ChatItem.Role.ASSISTANT -> "সহকারী"
                ChatItem.Role.SYSTEM -> "সিস্টেম"
                ChatItem.Role.ERROR -> "সমস্যা"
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
            tvTime.text = TIME_FORMAT.format(Date(item.timestampMs))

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
                for (option in item.options) {
                    val button = Button(ctx).apply {
                        text = option
                        textSize = 13f
                        isAllCaps = false
                        minHeight = dp(ctx, 48)
                        maxWidth = (ctx.resources.displayMetrics.widthPixels * 0.78f).toInt()
                        setTextColor(ContextCompat.getColor(ctx, R.color.on_primary_container))
                        background = rounded(ctx, R.color.primary_container, radiusDp = 12f)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { topMargin = dp(ctx, 6) }
                        setOnClickListener { onOption(option) }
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
            val (icon, label, color) = when (item.status) {
                ChatItem.ToolStatus.RUNNING -> Triple("…", "চলছে", R.color.warning)
                ChatItem.ToolStatus.DONE -> Triple("✓", "হয়েছে", R.color.success)
                ChatItem.ToolStatus.FAILED -> Triple("✕", "হয়নি", R.color.error)
                ChatItem.ToolStatus.INFO -> Triple("•", "", R.color.info)
            }
            tvIcon.text = icon
            tvIcon.setTextColor(ContextCompat.getColor(ctx, color))
            tvStatus.text = label
            tvStatus.setTextColor(ContextCompat.getColor(ctx, color))
        }
    }

    private fun dp(ctx: android.content.Context, value: Int): Int =
        (value * ctx.resources.displayMetrics.density).toInt()

    private fun rounded(ctx: android.content.Context, colorRes: Int, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * ctx.resources.displayMetrics.density
            setColor(ContextCompat.getColor(ctx, colorRes))
        }

    private companion object {
        const val VIEW_MESSAGE = 1
        const val VIEW_TOOL_STEP = 2
        val TIME_FORMAT = SimpleDateFormat("HH:mm", Locale.US)
    }
}
