package com.farid.websitebuilder.core

/**
 * Core domain models shared by chat, background work, connectors and UI.
 *
 * Plain data classes only: no Android types, no JSON library types, so they
 * can be built and asserted on in JVM unit tests. Timestamps are epoch
 * milliseconds. Ids are opaque strings assigned by the server (or locally
 * with a `local-` prefix before the server confirms them).
 */

/** Who produced a chat message. */
enum class MessageRole {
    USER,
    ASSISTANT,
    SYSTEM,
    TOOL,
    ERROR,
}

/** Top-level agent mode, mirroring the website's four modes. */
enum class AgentMode {
    GENERAL,
    CODER,
    IMAGE,
    SEARCH,
}

/** Lifecycle of one tool invocation inside an agent turn. */
enum class ToolCallStatus {
    PENDING,
    RUNNING,
    SUCCEEDED,
    FAILED,
    CANCELLED,
}

/** Connection state of an external connector (direct REST, or site MCP bridge for MCP servers). */
enum class ConnectorStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    NEEDS_CREDENTIALS,
    ERROR,
    DISABLED,
}

/** A file or image attached to a message. [uri] is a content/file/remote URI string. */
data class Attachment(
    val id: String,
    val name: String = "",
    val mimeType: String = "",
    val uri: String = "",
    val sizeBytes: Long = 0L,
) {
    /**
     * [sizeBytes] clamped at 0. The raw field stays unvalidated so a
     * corrupt stored record cannot crash a whole index read; display
     * and accounting code should use this.
     */
    val sizeBytesClamped: Long get() = sizeBytes.coerceAtLeast(0L)
}

/**
 * One tool invocation made by the agent during a turn.
 * [argumentsJson] and [resultJson] are raw JSON text (parse with [Json]);
 * keeping them as text avoids coupling the model to any JSON library and
 * preserves exactly what the server sent.
 */
data class ToolCall(
    val id: String,
    val name: String,
    val argumentsJson: String = "{}",
    val status: ToolCallStatus = ToolCallStatus.PENDING,
    val resultJson: String? = null,
    /** Short human-readable summary for the action-history UI. */
    val summary: String = "",
    val startedAtMs: Long = 0L,
    val finishedAtMs: Long = 0L,
    /**
     * Opaque provider echo payload for this call (`extra_content`,
     * e.g. Gemini thought_signature), raw JSON object text.
     * Persisted so history replay can echo it verbatim — Gemini
     * 3+ rejects a replayed function call without its signature.
     * Never shown in UI, never a secret the user typed.
     */
    val extraContentJson: String? = null,
) {
    val isFinished: Boolean
        get() = status == ToolCallStatus.SUCCEEDED ||
            status == ToolCallStatus.FAILED ||
            status == ToolCallStatus.CANCELLED

    val durationMs: Long
        get() = if (startedAtMs > 0L && finishedAtMs >= startedAtMs) {
            finishedAtMs - startedAtMs
        } else {
            0L
        }
}

/** One message in a chat session. */
data class ChatMessage(
    val id: String,
    val sessionId: String = "",
    val role: MessageRole = MessageRole.ASSISTANT,
    val content: String = "",
    val createdAtMs: Long = System.currentTimeMillis(),
    /** Model that produced this message, when known (assistant messages). */
    val model: String = "",
    val toolCalls: List<ToolCall> = emptyList(),
    val attachments: List<Attachment> = emptyList(),
    /** True while tokens are still streaming into [content]. */
    val isStreaming: Boolean = false,
    /** True for a failed turn rendered as an error bubble. */
    val isError: Boolean = false,
    /** Checkpoint id that can restore project state to just before this turn. */
    val checkpointId: String? = null,
    val durationMs: Long = 0L,
) {
    /** Convenience alias; [content] is the canonical field. */
    val text: String get() = content

    /** [durationMs] clamped at 0 (see Attachment.sizeBytesClamped). */
    val durationMsClamped: Long get() = durationMs.coerceAtLeast(0L)
}

/** One chat / project session shown in the drawer. */
data class Session(
    val id: String,
    val title: String = "",
    val mode: AgentMode = AgentMode.CODER,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
    val messageCount: Int = 0,
    /** Server project id backing the preview/artifacts, when one exists. */
    val projectId: String? = null,
    /** Preview URL for the built site, when one exists. */
    val previewUrl: String? = null,
    /** True while an agent turn is running in this session. */
    val isRunning: Boolean = false,
    /** Last message preview for the session list. */
    val lastMessagePreview: String = "",
) {
    /** [messageCount] clamped at 0 (see Attachment.sizeBytesClamped). */
    val messageCountClamped: Int get() = messageCount.coerceAtLeast(0)
}

/**
 * One event from the streaming agent-turn channel (SSE).
 *
 * A flat data class with a [type] discriminator instead of a sealed hierarchy:
 * the server can add event kinds without breaking older app versions, and
 * unknown kinds arrive as [Type.UNKNOWN] with the raw payload in [rawJson].
 */
data class AgentEvent(
    val type: Type,
    val sessionId: String = "",
    /** Turn id this event belongs to, when the server provides one. */
    val turnId: String = "",
    /** Text payload: token delta, status line, question or error message. */
    val text: String = "",
    val message: ChatMessage? = null,
    val toolCall: ToolCall? = null,
    /** Raw progress as reported; read [progressPercentClamped]. */
    val progressPercent: Int = -1,
    /** Raw JSON payload exactly as received, for forward compatibility. */
    val rawJson: String = "",
    val timestampMs: Long = System.currentTimeMillis(),
    /** Optional pre-turn version snapshot id produced during this turn. */
    val checkpointId: String? = null,
) {
    /** 0..100 when the server reports progress, otherwise -1. */
    val progressPercentClamped: Int
        get() = if (progressPercent < 0) {
            -1
        } else {
            progressPercent.coerceAtMost(100)
        }

    enum class Type {
        TURN_STARTED,
        TEXT_DELTA,
        STATUS,
        TOOL_STARTED,
        TOOL_FINISHED,
        QUESTION,
        PREVIEW_READY,
        TURN_DONE,
        ERROR,
        UNKNOWN,
    }

    val isTerminal: Boolean
        get() = type == Type.TURN_DONE || type == Type.ERROR

    companion object {
        fun textDelta(sessionId: String, turnId: String, delta: String): AgentEvent =
            AgentEvent(Type.TEXT_DELTA, sessionId = sessionId, turnId = turnId, text = delta)

        fun status(sessionId: String, turnId: String, status: String): AgentEvent =
            AgentEvent(Type.STATUS, sessionId = sessionId, turnId = turnId, text = status)

        fun error(sessionId: String, turnId: String, message: String): AgentEvent =
            AgentEvent(Type.ERROR, sessionId = sessionId, turnId = turnId, text = message)

        fun done(
            sessionId: String,
            turnId: String,
            checkpointId: String? = null,
        ): AgentEvent = AgentEvent(
            Type.TURN_DONE,
            sessionId = sessionId,
            turnId = turnId,
            checkpointId = checkpointId,
        )
    }
}

/**
 * State of one external connector as shown in the Keys/Connectors
 * screen. Honesty label: [viaSiteMcp] distinguishes a connector
 * reached through the site's MCP bridge (tools run on the site,
 * credentials stay server-side) from a direct on-device REST
 * connector — the UI must never present one as the other.
 * Holds no credentials: secrets live in encrypted storage / on the server,
 * never in this model.
 */
data class ConnectorState(
    val id: String,
    val name: String,
    val description: String = "",
    val status: ConnectorStatus = ConnectorStatus.DISCONNECTED,
    val enabled: Boolean = false,
    /** True when the user must supply a credential before it can connect. */
    val needsCredentials: Boolean = false,
    /** Last status/error line to show under the connector name. */
    val message: String = "",
    val lastCheckedAtMs: Long = 0L,
    /** True when this connector runs via the site MCP bridge. */
    val viaSiteMcp: Boolean = false,
) {
    /** Plain-words transport label for the UI (honesty, S7). */
    val transportLabelBn: String
        get() = if (viaSiteMcp) {
            "সাইটের MCP দিয়ে চলে (টুল সাইটে চলে)"
        } else {
            "সরাসরি এই ফোন থেকে চলে"
        }

    /** A DISABLED connector is never enabled, whatever was stored. */
    val isEnabled: Boolean get() = enabled && status != ConnectorStatus.DISABLED

    val isConnected: Boolean get() = status == ConnectorStatus.CONNECTED
}
