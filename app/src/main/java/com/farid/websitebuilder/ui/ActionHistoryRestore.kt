package com.farid.websitebuilder.ui

import com.farid.websitebuilder.core.ChatMessage
import com.farid.websitebuilder.core.Json
import com.farid.websitebuilder.core.JsonValue
import com.farid.websitebuilder.core.ToolCall
import com.farid.websitebuilder.core.ToolCallStatus

/**
 * Durability for the in-chat Action history card: rebuild tool
 * steps from the persisted transcript ([ChatMessage.toolCalls])
 * so a kill/relaunch, a turn that ran in the background, or a
 * turn in another chat still gets its card — live broadcasts are
 * only an overlay, never the sole source. Pure (no Android), so
 * reconstruction / merge / sweep are unit-testable.
 *
 * Merge contract ([mergeSteps]): steps join by id; a terminal
 * state beats RUNNING on either side (a missed finish broadcast
 * must not resurrect a spinner, and a stale restored RUNNING row
 * must not erase a live finish); when both sides are terminal
 * but disagree, the persisted record wins the status while the
 * live copy fills any blank detail fields.
 *
 * Sweep contract ([sweepRunning]): once a turn is known over —
 * done/error broadcast, or a restore where the chat has no live
 * turn (process death) — a step still RUNNING never finished.
 * It is closed as cancelled with an honest interrupted note,
 * never left spinning and never shown as done/failed.
 */
object ActionHistoryRestore {

    /** Newest tool steps kept per chat in memory / on restore. */
    const val MAX_STEPS_PER_CHAT: Int = 400

    /** Chats whose live steps are stashed in memory at once. */
    const val MAX_STASHED_CHATS: Int = 20

    const val INTERRUPTED_NOTE: String =
        "Interrupted before it finished."

    private const val MAX_TITLE_CHARS: Int = 200
    private const val MAX_FIELD_CHARS: Int = 2_000

    /**
     * Rebuild steps from stored messages, oldest first. The same
     * call can be persisted on several messages (cumulative round
     * records): dedupe by id, last record wins the content.
     * PENDING/RUNNING records stay RUNNING here — the caller
     * sweeps them when it knows no turn is live for the chat.
     */
    fun stepsFromMessages(
        messages: List<ChatMessage>,
        maxSteps: Int = MAX_STEPS_PER_CHAT,
    ): List<ChatItem.ToolStep> {
        val byId = LinkedHashMap<String, ChatItem.ToolStep>()
        for (message in messages) {
            message.toolCalls.forEachIndexed { index, call ->
                val step = stepFromToolCall(
                    call,
                    fallbackId = "restored-${message.id}-$index",
                    fallbackAtMs = message.createdAtMs,
                )
                byId[step.id] = step
            }
        }
        val sorted = byId.values.sortedBy { step ->
            step.startedAtMs ?: step.finishedAtMs ?: Long.MAX_VALUE
        }
        return capSteps(sorted, maxSteps)
    }

    /** One persisted [ToolCall] as a transcript step. */
    fun stepFromToolCall(
        call: ToolCall,
        fallbackId: String,
        fallbackAtMs: Long,
    ): ChatItem.ToolStep {
        val cancelled = call.status == ToolCallStatus.CANCELLED
        val failed = call.status == ToolCallStatus.FAILED
        val parsedResult = call.resultJson?.let { Json.parseOrNull(it) }
        val resultText = call.resultJson?.let { raw ->
            val inner = parsedResult?.get("result")
            (inner as? JsonValue.Str)?.value ?: raw
        }.orEmpty()
        val diffText = (parsedResult?.get("diff") as? JsonValue.Str)?.value
            .orEmpty()
        val arguments = call.argumentsJson.trim()
            .takeIf { it.isNotEmpty() && it != "{}" && it != "null" }
            .orEmpty()
        val startedAt = call.startedAtMs.takeIf { it > 0L }
            ?: fallbackAtMs.takeIf { it > 0L }
        val finishedAt = call.finishedAtMs.takeIf { it > 0L }
            ?: if (call.isFinished) startedAt else null
        return ChatItem.ToolStep(
            id = call.id.ifBlank { fallbackId },
            title = call.summary.ifBlank { call.name }
                .ifBlank { "Tool call" }
                .take(MAX_TITLE_CHARS),
            status = when (call.status) {
                ToolCallStatus.SUCCEEDED -> ChatItem.ToolStatus.DONE
                ToolCallStatus.FAILED,
                ToolCallStatus.CANCELLED -> ChatItem.ToolStatus.FAILED
                ToolCallStatus.PENDING,
                ToolCallStatus.RUNNING -> ChatItem.ToolStatus.RUNNING
            },
            toolName = call.name.take(MAX_TITLE_CHARS),
            argumentsSummary = arguments.take(MAX_FIELD_CHARS),
            resultSummary = if (failed || cancelled) {
                ""
            } else {
                resultText.take(MAX_FIELD_CHARS)
            },
            diffSummary = if (failed || cancelled) {
                ""
            } else {
                diffText.take(MAX_FIELD_CHARS)
            },
            errorSummary = if (failed || cancelled) {
                resultText.take(MAX_FIELD_CHARS)
            } else {
                ""
            },
            startedAtMs = startedAt,
            finishedAtMs = finishedAt,
            cancelled = cancelled,
        )
    }

    /**
     * Merge restored (persisted) steps with the live stash /
     * on-screen steps by id. See the merge contract above.
     */
    fun mergeSteps(
        restored: List<ChatItem.ToolStep>,
        live: List<ChatItem.ToolStep>,
        maxSteps: Int = MAX_STEPS_PER_CHAT,
    ): List<ChatItem.ToolStep> {
        val byId = LinkedHashMap<String, ChatItem.ToolStep>()
        for (step in restored) {
            val existing = byId[step.id]
            byId[step.id] = if (existing == null) {
                step
            } else {
                mergePair(existing, step)
            }
        }
        for (step in live) {
            val existing = byId[step.id]
            byId[step.id] = if (existing == null) {
                step
            } else {
                mergePair(existing, step)
            }
        }
        return capSteps(byId.values.toList(), maxSteps)
    }

    private fun isTerminal(step: ChatItem.ToolStep): Boolean =
        step.cancelled || step.status != ChatItem.ToolStatus.RUNNING

    private fun mergePair(
        persisted: ChatItem.ToolStep,
        live: ChatItem.ToolStep,
    ): ChatItem.ToolStep {
        val persistedTerminal = isTerminal(persisted)
        val liveTerminal = isTerminal(live)
        // Terminal beats running; conflicting terminals trust the
        // persisted record; agreeing terminals / both running
        // take the live copy (fresher detail fields).
        val base = when {
            persistedTerminal && !liveTerminal -> persisted
            liveTerminal && !persistedTerminal -> live
            persistedTerminal && liveTerminal &&
                (persisted.status != live.status ||
                    persisted.cancelled != live.cancelled) -> persisted
            else -> live
        }
        val other = if (base === persisted) live else persisted
        val startedAt = listOfNotNull(
            persisted.startedAtMs?.takeIf { it > 0L },
            live.startedAtMs?.takeIf { it > 0L },
        ).minOrNull()
        return base.copy(
            title = base.title.ifBlank { other.title },
            detail = base.detail.ifBlank { other.detail },
            toolName = base.toolName.ifBlank { other.toolName },
            argumentsSummary = base.argumentsSummary.ifBlank {
                other.argumentsSummary
            },
            resultSummary = base.resultSummary.ifBlank {
                other.resultSummary
            },
            diffSummary = base.diffSummary.ifBlank {
                other.diffSummary
            },
            errorSummary = base.errorSummary.ifBlank {
                other.errorSummary
            },
            startedAtMs = startedAt,
            finishedAtMs = if (isTerminal(base)) {
                base.finishedAtMs?.takeIf { it > 0L }
                    ?: other.finishedAtMs?.takeIf { it > 0L }
                    ?: startedAt
            } else {
                null
            },
            agentLabel = base.agentLabel.ifBlank { other.agentLabel },
            trainsOnPrompts = base.trainsOnPrompts ||
                other.trainsOnPrompts,
        )
    }

    /**
     * Close every still-RUNNING step as interrupted/cancelled.
     * Call only when the turn is known over (turn-end broadcast,
     * or restore with no live turn for the chat). Terminal steps
     * pass through untouched.
     */
    fun sweepRunning(
        steps: List<ChatItem.ToolStep>,
        nowMs: Long,
    ): List<ChatItem.ToolStep> = steps.map { step ->
        if (step.status == ChatItem.ToolStatus.RUNNING &&
            !step.cancelled
        ) {
            step.copy(
                status = ChatItem.ToolStatus.FAILED,
                cancelled = true,
                finishedAtMs = step.finishedAtMs
                    ?.takeIf { it > 0L } ?: nowMs,
                errorSummary = step.errorSummary.ifBlank {
                    INTERRUPTED_NOTE
                },
            )
        } else {
            step
        }
    }

    /**
     * Bound a step list: drop the oldest finished steps first so
     * a live run is never truncated mid-flight; only when every
     * step is running does the oldest running step go.
     */
    fun capSteps(
        steps: List<ChatItem.ToolStep>,
        maxSteps: Int = MAX_STEPS_PER_CHAT,
    ): List<ChatItem.ToolStep> {
        val max = maxSteps.coerceAtLeast(0)
        if (steps.size <= max) return steps
        val kept = steps.toMutableList()
        while (kept.size > max) {
            val dropIndex = kept.indexOfFirst { isTerminal(it) }
                .takeIf { it >= 0 } ?: 0
            kept.removeAt(dropIndex)
        }
        return kept
    }

    /**
     * Stash one chat's live steps, bounding both the per-chat
     * list and the number of stashed chats. Eviction is safe:
     * an evicted chat rebuilds its card from the persisted
     * transcript on next open ([stepsFromMessages]).
     */
    fun stashSteps(
        stash: MutableMap<String, List<ChatItem.ToolStep>>,
        sessionId: String,
        steps: List<ChatItem.ToolStep>,
        maxChats: Int = MAX_STASHED_CHATS,
        maxSteps: Int = MAX_STEPS_PER_CHAT,
    ) {
        if (sessionId.isBlank()) return
        stash[sessionId] = capSteps(steps, maxSteps)
        val max = maxChats.coerceAtLeast(1)
        while (stash.size > max) {
            val evict = stash.keys.firstOrNull { it != sessionId }
                ?: break
            stash.remove(evict)
        }
    }

    /**
     * AGENT_EVENT tool status -> (step status, cancelled).
     * "cancelled" is its own wire value end-to-end: a stopped
     * tool renders ⊘ Cancelled, never ✕ Failed or ✓ Done.
     * Unknown/absent stays RUNNING (the start broadcast).
     */
    fun parseBroadcastStatus(
        raw: String?,
    ): Pair<ChatItem.ToolStatus, Boolean> = when (raw) {
        "done" -> ChatItem.ToolStatus.DONE to false
        "failed", "error" -> ChatItem.ToolStatus.FAILED to false
        "cancelled" -> ChatItem.ToolStatus.FAILED to true
        "info" -> ChatItem.ToolStatus.INFO to false
        else -> ChatItem.ToolStatus.RUNNING to false
    }
}
