package com.farid.websitebuilder.ui

import java.util.Calendar
import java.util.TimeZone

/**
 * Pure data + formatting for the "is working" panel ([WorkingPanel]).
 *
 * No Android types on purpose: day grouping, Bengali clock/relative-time
 * text, tool-name labels, permission labels and the share summary are all
 * plain functions over epoch-ms values, so they can be compiled and unit
 * tested on the JVM without the Android SDK (same pattern as core/Models).
 *
 * The UI file maps the app's real sources onto [WorkingTask]:
 * subagent slices (`Wiring.sliceStates`), persisted tool calls
 * (`SessionStore` messages), live chat tool steps, the background agent
 * job and the live call. This file never invents tasks — it only groups
 * and labels what it is given.
 */

/** Lifecycle of one row in the panel's Activity list. */
enum class WorkingTaskStatus(val labelBn: String) {
    QUEUED("অপেক্ষায়"),
    RUNNING("চলছে"),
    DONE("শেষ"),
    FAILED("ব্যর্থ"),
    CANCELLED("বন্ধ করা হয়েছে"),
    INFO("তথ্য"),
}

/**
 * One task row: title, subtitle, clock time and a status icon in the UI.
 * [startedAtMs]/[finishedAtMs] are epoch ms; both null means "happening
 * now, exact start unknown" (live tool steps carry no timestamp) and the
 * row groups under today.
 */
data class WorkingTask(
    val id: String,
    val title: String,
    val subtitle: String = "",
    val status: WorkingTaskStatus = WorkingTaskStatus.QUEUED,
    val startedAtMs: Long? = null,
    val finishedAtMs: Long? = null,
    /** Expandable detail shown when the row is tapped. */
    val detail: String = "",
) {
    /** Best single timestamp for grouping/sorting; null = undated live row. */
    val sortTimeMs: Long? get() = finishedAtMs ?: startedAtMs

    val isActive: Boolean
        get() = status == WorkingTaskStatus.RUNNING ||
            status == WorkingTaskStatus.QUEUED
}

/** Day buckets for the Activity (and History) lists, newest first. */
enum class WorkingDayGroup(val labelBn: String) {
    TODAY("আজ"),
    YESTERDAY("গতকাল"),
    EARLIER("আগের কাজ"),
}

object WorkingPanelData {

    // ------------------------------------------------------------- grouping

    /** Which day bucket [timestampMs] falls in, relative to [nowMs]. */
    fun dayGroupOf(
        timestampMs: Long?,
        nowMs: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): WorkingDayGroup {
        // Undated rows are live steps happening right now.
        // Future timestamps (clock skew) clamp to now: today, never earlier.
        val ts = (timestampMs ?: return WorkingDayGroup.TODAY).coerceAtMost(nowMs)
        val startToday = startOfDayMs(nowMs, timeZone)
        // Calendar arithmetic, not -86_400_000: DST days are 23/25h long.
        val cal = Calendar.getInstance(timeZone)
        cal.timeInMillis = startToday
        cal.add(Calendar.DAY_OF_YEAR, -1)
        val startYesterday = cal.timeInMillis
        return when {
            ts >= startToday -> WorkingDayGroup.TODAY
            ts >= startYesterday -> WorkingDayGroup.YESTERDAY
            else -> WorkingDayGroup.EARLIER
        }
    }

    private fun startOfDayMs(nowMs: Long, timeZone: TimeZone): Long {
        val cal = Calendar.getInstance(timeZone)
        cal.timeInMillis = nowMs
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    /**
     * Group tasks by day (today first, empty groups omitted). Inside a
     * group: running first, then queued, then the rest newest-first, so
     * what needs attention is always at the top.
     */
    fun groupTasks(
        tasks: List<WorkingTask>,
        nowMs: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): List<Pair<WorkingDayGroup, List<WorkingTask>>> {
        val byGroup = tasks.groupBy { dayGroupOf(it.sortTimeMs, nowMs, timeZone) }
        return WorkingDayGroup.entries.mapNotNull { group ->
            val rows = byGroup[group]?.sortedWith(taskComparator) ?: return@mapNotNull null
            if (rows.isEmpty()) null else group to rows
        }
    }

    private val taskComparator: Comparator<WorkingTask> =
        compareBy<WorkingTask> { statusRank(it.status) }
            .thenByDescending { it.sortTimeMs ?: Long.MAX_VALUE }

    private fun statusRank(status: WorkingTaskStatus): Int = when (status) {
        WorkingTaskStatus.RUNNING -> 0
        WorkingTaskStatus.QUEUED -> 1
        WorkingTaskStatus.FAILED -> 2
        WorkingTaskStatus.INFO -> 3
        WorkingTaskStatus.DONE -> 4
        WorkingTaskStatus.CANCELLED -> 5
    }

    /** True when anything is running/queued or the agent job is live. */
    fun isWorking(tasks: List<WorkingTask>, agentRunning: Boolean): Boolean =
        agentRunning || tasks.any { it.isActive }

    /** Tasks that belong to today (for the header count + share text). */
    fun todayTasks(
        tasks: List<WorkingTask>,
        nowMs: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): List<WorkingTask> =
        tasks.filter { dayGroupOf(it.sortTimeMs, nowMs, timeZone) == WorkingDayGroup.TODAY }

    // ------------------------------------------------------------ Bengali text

    private val BN_DIGITS = charArrayOf('০', '১', '২', '৩', '৪', '৫', '৬', '৭', '৮', '৯')

    /** Convert ASCII digits in [text] to Bengali digits; other chars pass through. */
    fun bnDigits(text: String): String {
        val out = StringBuilder(text.length)
        for (ch in text) {
            out.append(if (ch in '0'..'9') BN_DIGITS[ch - '0'] else ch)
        }
        return out.toString()
    }

    fun bnNumber(value: Int): String = bnDigits(value.toString())

    fun bnNumber(value: Long): String = bnDigits(value.toString())

    /**
     * Wall-clock time in Bengali digits, e.g. "২:৩৫ PM". AM/PM stays Latin
     * because that is how phone clocks in Bangladesh normally show it.
     */
    fun formatClockBn(
        timestampMs: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String {
        val cal = Calendar.getInstance(timeZone)
        cal.timeInMillis = timestampMs
        val hour24 = cal.get(Calendar.HOUR_OF_DAY)
        val minute = cal.get(Calendar.MINUTE)
        val hour12 = when {
            hour24 == 0 -> 12
            hour24 > 12 -> hour24 - 12
            else -> hour24
        }
        val suffix = if (hour24 < 12) "AM" else "PM"
        val minuteText = if (minute < 10) "0$minute" else minute.toString()
        return bnDigits("$hour12:$minuteText") + " " + suffix
    }

    private val MONTHS_BN = arrayOf(
        "জানুয়ারি", "ফেব্রুয়ারি", "মার্চ", "এপ্রিল", "মে", "জুন",
        "জুলাই", "আগস্ট", "সেপ্টেম্বর", "অক্টোবর", "নভেম্বর", "ডিসেম্বর",
    )

    /** e.g. "১৪ ডিসেম্বর" (year appended only when it is not the current year). */
    fun formatDateBn(
        timestampMs: Long,
        nowMs: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String {
        val cal = Calendar.getInstance(timeZone)
        cal.timeInMillis = timestampMs
        val nowCal = Calendar.getInstance(timeZone)
        nowCal.timeInMillis = nowMs
        val base = "${bnNumber(cal.get(Calendar.DAY_OF_MONTH))} " +
            MONTHS_BN[cal.get(Calendar.MONTH)]
        return if (cal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR)) {
            base
        } else {
            base + " " + bnNumber(cal.get(Calendar.YEAR))
        }
    }

    /**
     * Short relative label for history/activity rows: "এইমাত্র",
     * "৫ মিনিট আগে", "২ ঘণ্টা আগে", "গতকাল ৯:১০ PM", "১২ ডিসেম্বর".
     */
    fun relativeBn(
        timestampMs: Long,
        nowMs: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String {
        val diffMs = (nowMs - timestampMs).coerceAtLeast(0L)
        return when {
            diffMs < 60_000L -> "এইমাত্র"
            diffMs < 3_600_000L -> "${bnNumber(diffMs / 60_000L)} মিনিট আগে"
            dayGroupOf(timestampMs, nowMs, timeZone) == WorkingDayGroup.TODAY ->
                "${bnNumber(diffMs / 3_600_000L)} ঘণ্টা আগে"
            dayGroupOf(timestampMs, nowMs, timeZone) == WorkingDayGroup.YESTERDAY ->
                "গতকাল ${formatClockBn(timestampMs, timeZone)}"
            else -> formatDateBn(timestampMs, nowMs, timeZone)
        }
    }

    /** Elapsed "০:১২" / "১:০৫:০৯" for a running row, Bengali digits. */
    fun formatElapsedBn(elapsedMs: Long): String {
        val totalSeconds = (elapsedMs / 1_000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3_600L
        val minutes = (totalSeconds % 3_600L) / 60L
        val seconds = totalSeconds % 60L
        val mm = if (minutes < 10 && hours > 0) "0$minutes" else minutes.toString()
        val ss = if (seconds < 10) "0$seconds" else seconds.toString()
        return bnDigits(if (hours > 0) "$hours:$mm:$ss" else "$minutes:$ss")
    }

    // -------------------------------------------------------------- tool names

    /**
     * Bengali label for an agent tool name (chat/ToolDefs). Unknown tools
     * fall back to the raw name with underscores spaced out — never hidden.
     */
    fun toolLabelBn(toolName: String): String = when (toolName.trim().lowercase()) {
        "write_file" -> "ফাইল লেখা"
        "edit_file" -> "ফাইল বদলানো"
        "read_file" -> "ফাইল পড়া"
        "list_files" -> "ফাইলের তালিকা দেখা"
        "delete_file" -> "ফাইল মোছা"
        "grep", "search_files" -> "ফাইলে খোঁজা"
        "delegate_slices" -> "টিমকে কাজ ভাগ করে দেওয়া"
        "ask_question" -> "আপনাকে প্রশ্ন করা"
        "browse_navigate" -> "ব্রাউজারে পেজ খোলা"
        "browse_click" -> "ব্রাউজারে ক্লিক"
        "browse_type" -> "ব্রাউজারে লেখা"
        "browse_snapshot" -> "পেজ দেখা"
        "browse_read_text" -> "পেজের লেখা পড়া"
        "browse_back" -> "ব্রাউজারে পিছনে যাওয়া"
        "browse_reload" -> "পেজ রিফ্রেশ"
        "web_fetch" -> "ওয়েবপেজ পড়া"
        "web_search" -> "ওয়েব সার্চ"
        else -> toolName.replace('_', ' ').trim().ifBlank { "কাজ" }
    }

    // ------------------------------------------------------------- permissions

    /** Bengali name + one-line purpose for a manifest permission. */
    data class PermissionLabel(val titleBn: String, val purposeBn: String)

    fun permissionLabelBn(permission: String): PermissionLabel = when (permission) {
        "android.permission.INTERNET" -> PermissionLabel(
            "ইন্টারনেট",
            "মডেল, সার্ভার ও ওয়েবসাইটের সঙ্গে যোগাযোগের জন্য",
        )
        "android.permission.RECORD_AUDIO" -> PermissionLabel(
            "মাইক্রোফোন",
            "লাইভ কল ও ভয়েসে কথা বলার জন্য",
        )
        "android.permission.POST_NOTIFICATIONS" -> PermissionLabel(
            "নোটিফিকেশন",
            "কাজ শেষ হলে বা উত্তরের দরকার হলে জানানোর জন্য",
        )
        "android.permission.FOREGROUND_SERVICE" -> PermissionLabel(
            "ব্যাকগ্রাউন্ডে কাজ",
            "অ্যাপ বন্ধ থাকলেও চলমান কাজ শেষ করার জন্য",
        )
        "android.permission.FOREGROUND_SERVICE_DATA_SYNC" -> PermissionLabel(
            "ব্যাকগ্রাউন্ডে কাজ (ডেটা)",
            "চলমান বিল্ড/সিঙ্ক ব্যাকগ্রাউন্ডে চালিয়ে যাওয়ার জন্য",
        )
        "android.permission.FOREGROUND_SERVICE_MICROPHONE" -> PermissionLabel(
            "ব্যাকগ্রাউন্ডে লাইভ কল",
            "স্ক্রিন বন্ধ থাকলেও লাইভ কল চালু রাখার জন্য",
        )
        "android.permission.MODIFY_AUDIO_SETTINGS" -> PermissionLabel(
            "অডিও সেটিংস",
            "কলের স্পিকার/মাইক ঠিকমতো চালানোর জন্য",
        )
        "android.permission.WAKE_LOCK" -> PermissionLabel(
            "স্ক্রিন/প্রসেসর জাগিয়ে রাখা",
            "লম্বা কাজের মাঝখানে ফোন ঘুমিয়ে কাজ না থামানোর জন্য",
        )
        "android.permission.RECEIVE_BOOT_COMPLETED" -> PermissionLabel(
            "ফোন চালু হলে শুরু",
            "রিস্টার্টের পর অসমাপ্ত কাজের খবর দেওয়ার জন্য",
        )
        else -> PermissionLabel(
            permission.substringAfterLast('.').replace('_', ' ').lowercase()
                .replaceFirstChar { it.uppercase() },
            "অ্যাপের কাজের জন্য দরকারি অনুমতি",
        )
    }

    // ------------------------------------------------------------------- share

    /**
     * Plain-text summary for the share sheet: today's real task counts and
     * titles only. No session ids, no file paths, no account details.
     */
    fun shareSummaryBn(
        assistantName: String,
        tasks: List<WorkingTask>,
        nowMs: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String {
        val today = todayTasks(tasks, nowMs, timeZone)
        val done = today.count { it.status == WorkingTaskStatus.DONE }
        val running = today.count { it.status == WorkingTaskStatus.RUNNING }
        val failed = today.count { it.status == WorkingTaskStatus.FAILED }
        val builder = StringBuilder()
        builder.append(sanitizeShareText(assistantName)).append(" — আজকের কাজ\n")
        if (today.isEmpty()) {
            builder.append("আজ এখনো কোনো কাজ হয়নি।")
            return builder.toString()
        }
        builder.append("মোট ").append(bnNumber(today.size)).append("টি কাজ")
        builder.append(", শেষ ").append(bnNumber(done)).append("টি")
        if (running > 0) builder.append(", চলছে ").append(bnNumber(running)).append("টি")
        if (failed > 0) builder.append(", ব্যর্থ ").append(bnNumber(failed)).append("টি")
        builder.append("\n")
        for (task in today.take(MAX_SHARE_TASKS)) {
            val mark = when (task.status) {
                WorkingTaskStatus.DONE -> "✓"
                WorkingTaskStatus.RUNNING -> "●"
                WorkingTaskStatus.FAILED -> "✕"
                WorkingTaskStatus.CANCELLED -> "⊘"
                WorkingTaskStatus.QUEUED -> "○"
                WorkingTaskStatus.INFO -> "•"
            }
            builder.append(mark).append(' ')
                .append(sanitizeShareText(task.title)).append('\n')
        }
        if (today.size > MAX_SHARE_TASKS) {
            builder.append("…আরো ")
                .append(bnNumber(today.size - MAX_SHARE_TASKS))
                .append("টি কাজ")
        }
        return builder.toString().trimEnd()
    }

    /** One line, no control chars, no path-like tokens (share privacy). */
    internal fun sanitizeShareText(text: String): String =
        text.replace(Regex("[\\p{Cc}\\p{Cf}]+"), " ")
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }
            .joinToString(" ") { token ->
                if (token.contains('/') || token.contains('\\')) "…" else token
            }
            .ifBlank { "কাজ" }

    private const val DAY_MS = 86_400_000L
    private const val MAX_SHARE_TASKS = 12
}
