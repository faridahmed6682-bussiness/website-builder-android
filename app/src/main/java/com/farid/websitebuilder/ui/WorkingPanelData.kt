package com.farid.websitebuilder.ui

import java.util.Calendar
import java.util.TimeZone

/**
 * Pure data + formatting for the "is working" panel ([WorkingPanel]).
 *
 * No Android types on purpose: day grouping, English clock/relative-time
 * text, tool-name labels, permission labels and the share summary are all
 * plain functions over epoch-ms values, so they can be compiled and unit
 * tested on the JVM without the Android SDK (same pattern as core/Models).
 * The only shared helpers are the pure scrub/cap functions from
 * ActivityFeed.kt, reused so share text is scrubbed exactly like
 * on-screen activity text instead of by a second, drifting copy.
 *
 * The UI file maps the app's real sources onto [WorkingTask]:
 * subagent slices (`Wiring.sliceStates`), persisted tool calls
 * (`SessionStore` messages), live chat tool steps, the background agent
 * job and the live call. This file never invents tasks — it only groups
 * and labels what it is given.
 */

/** Lifecycle of one row in the panel's Activity list. */
enum class WorkingTaskStatus(val labelBn: String) {
    QUEUED("Queued"),
    RUNNING("Running"),
    DONE("Done"),
    FAILED("Failed"),
    CANCELLED("Cancelled"),
    INFO("Info"),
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
    /**
     * Best single timestamp for grouping/sorting; null = undated
     * live row. Non-positive stamps are the persisted "unknown"
     * sentinel, not the epoch, and a finish before its start
     * (clock skew on a restored row) must not group the row into
     * an earlier day than it started.
     */
    val sortTimeMs: Long?
        get() = listOfNotNull(
            startedAtMs?.takeIf { it > 0L },
            finishedAtMs?.takeIf { it > 0L },
        ).maxOrNull()

    val isActive: Boolean
        get() = status == WorkingTaskStatus.RUNNING ||
            status == WorkingTaskStatus.QUEUED
}

/** Day buckets for the Activity (and History) lists, newest first. */
enum class WorkingDayGroup(val labelBn: String) {
    TODAY("Today"),
    YESTERDAY("Yesterday"),
    EARLIER("Earlier"),
}

object WorkingPanelData {

    private val CONTROL_CHARS_REGEX = Regex("[\\p{Cc}\\p{Cf}]+")
    private val WHITESPACE_SPLIT_REGEX = Regex("\\s+")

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
        val byGroup = dedupeTasks(tasks)
            .groupBy { dayGroupOf(it.sortTimeMs, nowMs, timeZone) }
        return WorkingDayGroup.entries.mapNotNull { group ->
            val rows = byGroup[group]?.sortedWith(taskComparator) ?: return@mapNotNull null
            if (rows.isEmpty()) null else group to rows
        }
    }

    /**
     * First row per non-blank id wins. The same task merged from
     * two sources (live + persisted) must not render or count
     * twice; blank ids are not an identity, so those rows are
     * all kept.
     */
    private fun dedupeTasks(tasks: List<WorkingTask>): List<WorkingTask> {
        val seen = HashSet<String>()
        return tasks.filter { task ->
            task.id.isBlank() || seen.add(task.id)
        }
    }

    private val taskComparator: Comparator<WorkingTask> =
        compareBy<WorkingTask> { statusRank(it.status) }
            .thenByDescending { task ->
                // Undated = happening now, so an undated active row
                // leads its group; an undated finished row has no
                // claim to "newest" and sinks below dated rows.
                task.sortTimeMs
                    ?: if (task.isActive) Long.MAX_VALUE else Long.MIN_VALUE
            }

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
        dedupeTasks(tasks).filter {
            dayGroupOf(it.sortTimeMs, nowMs, timeZone) == WorkingDayGroup.TODAY
        }

    // ------------------------------------------------------------- English text
    // The bn* / *Bn names below are legacy API kept for callers in
    // other files; every value they produce is English now.

    /**
     * Normalize any Bengali digits in [text] to English (ASCII)
     * digits; all other chars pass through unchanged.
     */
    fun bnDigits(text: String): String {
        val out = StringBuilder(text.length)
        for (ch in text) {
            out.append(
                if (ch in '\u09E6'..'\u09EF') '0' + (ch - '\u09E6') else ch,
            )
        }
        return out.toString()
    }

    fun bnNumber(value: Int): String = bnDigits(value.toString())

    fun bnNumber(value: Long): String = bnDigits(value.toString())

    /** Wall-clock time in English digits, e.g. "2:35 PM". */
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
        return "$hour12:$minuteText $suffix"
    }

    private val MONTHS_EN = arrayOf(
        "January", "February", "March", "April", "May", "June",
        "July", "August", "September", "October", "November", "December",
    )

    /** e.g. "December 14" (year appended only when it is not the current year). */
    fun formatDateBn(
        timestampMs: Long,
        nowMs: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String {
        val cal = Calendar.getInstance(timeZone)
        cal.timeInMillis = timestampMs
        val nowCal = Calendar.getInstance(timeZone)
        nowCal.timeInMillis = nowMs
        val base = MONTHS_EN[cal.get(Calendar.MONTH)] + " " +
            bnNumber(cal.get(Calendar.DAY_OF_MONTH))
        return if (cal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR)) {
            base
        } else {
            base + ", " + bnNumber(cal.get(Calendar.YEAR))
        }
    }

    /**
     * Short relative label for history/activity rows: "Just now",
     * "5 minutes ago", "2 hours ago", "Yesterday 9:10 PM", "December 12".
     */
    fun relativeBn(
        timestampMs: Long,
        nowMs: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String {
        // Non-positive = unknown stamp (legacy/restored rows);
        // "January 1, 1970" in a history list is never the truth.
        if (timestampMs <= 0L) return "Unknown"
        val diffMs = (nowMs - timestampMs).coerceAtLeast(0L)
        val minutes = diffMs / 60_000L
        val hours = diffMs / 3_600_000L
        return when {
            diffMs < 60_000L -> "Just now"
            diffMs < 3_600_000L ->
                "${bnNumber(minutes)} ${if (minutes == 1L) "minute" else "minutes"} ago"
            dayGroupOf(timestampMs, nowMs, timeZone) == WorkingDayGroup.TODAY ->
                "${bnNumber(hours)} ${if (hours == 1L) "hour" else "hours"} ago"
            dayGroupOf(timestampMs, nowMs, timeZone) == WorkingDayGroup.YESTERDAY ->
                "Yesterday ${formatClockBn(timestampMs, timeZone)}"
            else -> formatDateBn(timestampMs, nowMs, timeZone)
        }
    }

    /** Elapsed "0:12" / "1:05:09" for a running row, English digits. */
    fun formatElapsedBn(elapsedMs: Long): String {
        val totalSeconds = (elapsedMs / 1_000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3_600L
        val minutes = (totalSeconds % 3_600L) / 60L
        val seconds = totalSeconds % 60L
        val mm = if (minutes < 10 && hours > 0) "0$minutes" else minutes.toString()
        val ss = if (seconds < 10) "0$seconds" else seconds.toString()
        return if (hours > 0) "$hours:$mm:$ss" else "$minutes:$ss"
    }

    // -------------------------------------------------------------- tool names

    /**
     * English label for an agent tool name (chat/ToolDefs). Unknown tools
     * fall back to the raw name with underscores spaced out — never hidden.
     */
    fun toolLabelBn(toolName: String): String = when (toolName.trim().lowercase()) {
        "write_file" -> "Write file"
        "append_file" -> "Append file"
        "edit_file" -> "Edit file"
        "read_file" -> "Read file"
        "list_files" -> "List files"
        "delete_file" -> "Delete file"
        "grep", "search_files" -> "Search files"
        "delegate_slices", "omo_coordinate" -> "Delegate tasks to team"
        "ask_question" -> "Ask you a question"
        "browse_navigate" -> "Open page in browser"
        "browse_click" -> "Click in browser"
        "browse_type" -> "Type in browser"
        "browse_snapshot" -> "View page"
        "browse_read_text" -> "Read page text"
        "browse_back" -> "Go back in browser"
        "browse_reload" -> "Reload page"
        "browse_scroll" -> "Scroll page"
        "browse_forward" -> "Go forward in browser"
        "browse_press_key" -> "Press key in browser"
        "browse_find" -> "Find text on page"
        "browse_hover" -> "Hover in browser"
        "browse_screenshot" -> "Screenshot page"
        "web_fetch" -> "Read web page (direct/Jina Reader)"
        "web_search" -> "Web search (grounded/free)"
        "analyze_project" -> "Analyze project"
        "read_multiple_files" -> "Read files"
        "multi_replace" -> "Edit file"
        "move_file" -> "Move file"
        "delete_dir" -> "Delete folder"
        "generate_image", "generate_image_pollinations" -> "Generate image"
        "read_skill" -> "Read skill"
        "list_skills" -> "List skills"
        "github_list_repos" -> "List GitHub repositories"
        "github_create_repo" -> "Create GitHub repository"
        "github_read_file" -> "Read GitHub file"
        "github_write_file" -> "Write GitHub file"
        "github_create_branch" -> "Create GitHub branch"
        "github_push_files" -> "Push files to GitHub"
        "github_list_issues" -> "List GitHub issues"
        "github_create_issue" -> "Create GitHub issue"
        "github_comment_issue" -> "Comment on GitHub issue"
        "github_list_pull_requests" -> "List GitHub pull requests"
        "github_create_draft_pull_request" -> "Create draft pull request"
        "github_actions_runs" -> "Check GitHub Actions runs"
        "github_list_releases" -> "List GitHub releases"
        "github_code_search" -> "Search GitHub code"
        "github_release" -> "Create GitHub release"
        "github_import" -> "Import GitHub repository"
        "gmail_list_recent" -> "List recent Gmail messages"
        "gmail_read_message" -> "Read Gmail message"
        "gmail_send" -> "Send email"
        "gmail_draft" -> "Save Gmail draft"
        "google_calendar_list_upcoming" -> "List upcoming calendar events"
        "calendar_create" -> "Create calendar event"
        "google_drive_list_files" -> "List Google Drive files"
        "google_docs_read" -> "Read Google Doc"
        "docs_create" -> "Create Google Doc"
        "deploy_site" -> "Deploy site"
        "google_sheets_read" -> "Read Google Sheet"
        "whatsapp_list_chats" -> "List WhatsApp chats"
        "whatsapp_read_messages" -> "Read WhatsApp messages"
        "whatsapp_send" -> "Send WhatsApp message"
        "multi_replace_file_content" -> "Edit file"
        "unknown_tool" -> "Unknown tool"
        "plan" -> "Plan"
        "verify_build", "run_check" -> "Verify build"
        "save_memory" -> "Save memory"
        "read_memory" -> "Read memory"
        "save_lesson" -> "Save lesson"
        "remind" -> "Set reminder"
        "list_reminders" -> "List reminders"
        "cancel_reminder" -> "Cancel reminder"
        "save_goal" -> "Save goal"
        "list_goals" -> "List goals"
        "save_version_snapshot" -> "Save version snapshot"
        "list_versions" -> "List versions"
        else -> {
            // Unknown tool: humanise, but never pass raw control
            // chars/newlines or an unbounded name into a row title.
            val humanised = toolName
                .replace(CONTROL_CHARS_REGEX, " ")
                .replace('_', ' ')
                .replace(WHITESPACE_SPLIT_REGEX, " ")
                .trim()
                .replaceFirstChar { it.uppercase() }
            ActivityStep.capText(
                scrubActivityText(humanised).ifBlank { "Task" },
                80,
            )
        }
    }

    // ------------------------------------------------------------- permissions

    /** English name + one-line purpose for a manifest permission. */
    data class PermissionLabel(val titleBn: String, val purposeBn: String)

    fun permissionLabelBn(permission: String): PermissionLabel = when (permission) {
        "android.permission.INTERNET" -> PermissionLabel(
            "Internet",
            "To communicate with models, servers and websites",
        )
        "android.permission.RECORD_AUDIO" -> PermissionLabel(
            "Microphone",
            "For live calls and voice conversations",
        )
        "android.permission.POST_NOTIFICATIONS" -> PermissionLabel(
            "Notifications",
            "To let you know when work finishes or needs your reply",
        )
        "android.permission.FOREGROUND_SERVICE" -> PermissionLabel(
            "Background work",
            "To finish running work even if the app is closed",
        )
        "android.permission.FOREGROUND_SERVICE_DATA_SYNC" -> PermissionLabel(
            "Background work (data)",
            "To keep builds/sync running in the background",
        )
        "android.permission.FOREGROUND_SERVICE_MICROPHONE" -> PermissionLabel(
            "Background live call",
            "To keep a live call going while the screen is off",
        )
        "android.permission.FOREGROUND_SERVICE_SPECIAL_USE" -> PermissionLabel(
            "Background work (special use)",
            "To keep long-running agent work going in the background",
        )
        "android.permission.MODIFY_AUDIO_SETTINGS" -> PermissionLabel(
            "Audio settings",
            "To run the call speaker/microphone correctly",
        )
        "android.permission.WAKE_LOCK" -> PermissionLabel(
            "Keep screen/processor awake",
            "So the phone does not sleep and stop long-running work",
        )
        "android.permission.RECEIVE_BOOT_COMPLETED" -> PermissionLabel(
            "Start when phone turns on",
            "To report unfinished work after a restart",
        )
        else -> PermissionLabel(
            permission.substringAfterLast('.').replace('_', ' ').trim()
                .lowercase()
                .replaceFirstChar { it.uppercase() }
                .ifBlank { "Permission" },
            "Permission needed for the app to work",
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
        val cancelled = today.count { it.status == WorkingTaskStatus.CANCELLED }
        val builder = StringBuilder()
        builder.append(
            sanitizeShareText(assistantName, maxChars = 60, fallback = "Assistant"),
        ).append(" — Today's tasks\n")
        if (today.isEmpty()) {
            builder.append("No tasks yet today.")
            return builder.toString()
        }
        builder.append("Total ").append(bnNumber(today.size))
            .append(if (today.size == 1) " task" else " tasks")
        builder.append(", ").append(bnNumber(done)).append(" done")
        if (running > 0) {
            builder.append(", ").append(bnNumber(running)).append(" running")
        }
        if (failed > 0) {
            builder.append(", ").append(bnNumber(failed)).append(" failed")
        }
        if (cancelled > 0) {
            builder.append(", ").append(bnNumber(cancelled)).append(" cancelled")
        }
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
            val more = today.size - MAX_SHARE_TASKS
            builder.append("…and ").append(bnNumber(more))
                .append(if (more == 1) " more task" else " more tasks")
        }
        return builder.toString().trimEnd()
    }

    /**
     * One line, capped, no control chars, no path-like or
     * email-like tokens, secret shapes scrubbed (share privacy:
     * a task title echoing "api_key=…" must not leave the phone
     * via the share sheet, and an unbounded title can blow the
     * share intent's transaction limit).
     */
    internal fun sanitizeShareText(
        text: String,
        maxChars: Int = 140,
        fallback: String = "Task",
    ): String {
        val cleaned = scrubActivityText(text)
            .replace(CONTROL_CHARS_REGEX, " ")
            .split(WHITESPACE_SPLIT_REGEX)
            .filter { it.isNotBlank() }
            .joinToString(" ") { token ->
                when {
                    token.contains('/') || token.contains('\\') -> "…"
                    // Email-like token (account detail, per doc above).
                    token.contains('@') &&
                        token.substringAfter('@').contains('.') -> "…"
                    else -> token
                }
            }
            .ifBlank { fallback }
        return ActivityStep.capText(cleaned, maxChars.coerceAtLeast(1))
    }

    private const val MAX_SHARE_TASKS = 12
}

/**
 * Short label for the header status (tvStatus, 88dp at 11sp —
 * about 16 characters before it ellipsizes mid-word). Known long
 * states map to short forms; anything else (a tool title, a
 * model label) is cut at a word boundary with an ellipsis. The
 * full text still shows in the working chip/panel; this only
 * keeps the header readable at 360dp.
 */
internal fun shortHeaderStatusLabel(raw: String): String {
    val clean = raw.trim().replace(Regex("\\s+"), " ")
    if (clean.isBlank()) return "Ready"
    return when {
        clean == "Working in another chat" -> "Other chat busy"
        clean.startsWith("Queued —") || clean.startsWith("Queued -") ->
            "Queued"
        clean.startsWith("The job is waiting") -> "Waiting to run"
        clean.startsWith("The job isn't running") -> "Not running"
        clean == "Something went wrong" -> "Failed"
        clean == "Queued job cancelled" -> "Cancelled"
        clean.length <= HEADER_STATUS_MAX_CHARS -> clean
        else -> {
            val cut = clean.take(HEADER_STATUS_MAX_CHARS)
            val boundary = cut.lastIndexOf(' ')
            (if (boundary >= 8) cut.take(boundary) else cut.trimEnd()) +
                "…"
        }
    }
}

internal const val HEADER_STATUS_MAX_CHARS: Int = 16
