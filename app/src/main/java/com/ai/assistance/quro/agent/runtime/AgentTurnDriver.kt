package com.ai.assistance.quro.agent.runtime

import android.content.Context
import com.ai.assistance.quro.data.model.ThinkingLevel

/**
 * S0 of the persistent agent runtime: the seam a task uses to actually drive a
 * turn, without the registry having to know which runner is behind it.
 *
 * This is a PORT, not a new engine. The only implementation in S0 is the
 * existing [com.ai.assistance.quro.debug.HeadlessChatRunner], so every call
 * still goes through the same ChatViewModel path the debug RPCs use and no
 * behaviour changes. S1 onwards can add implementations without touching
 * callers.
 */
interface AgentTurnDriver {
    /**
     * Run one turn for [agentId] with [prompt].
     *
     * [agentId] is the runtime's agent identity. The headless implementation
     * has no agent table of its own yet, so it falls back to [TurnContext.sessionId]
     * when present and treats [agentId] as the session id otherwise.
     */
    suspend fun runTurn(agentId: String, prompt: String, ctx: TurnContext): TurnResult
}

/**
 * Everything a turn needs that is not the prompt itself.
 *
 * [context] is the application context: the driver sits below the ViewModel
 * layer and has no Context of its own. It is kept here rather than in the
 * driver constructor so the port stays stateless and one instance can serve
 * every task.
 */
data class TurnContext(
    val context: Context,
    /** The session the turn runs in; null lets the driver resolve one. */
    val sessionId: String? = null,
    val thinkingLevel: ThinkingLevel? = null,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    /** S5: same trace id used by the bus envelope and checkpoint rows. */
    val traceId: String? = null,
) {
    companion object {
        /** Same default the debug prompt RPC uses for a blocking call. */
        const val DEFAULT_TIMEOUT_MS = 5 * 60_000L
    }
}

/** Terminal-or-not outcome of one turn. */
enum class TurnStatus {
    COMPLETED,
    RUNNING,
    QUEUED,
    REJECTED,
    TIMEOUT,
    ERROR;

    val wire: String get() = name.lowercase()
}

/** What a turn produced. [text] is the assistant text when the turn completed. */
data class TurnResult(
    val status: TurnStatus,
    val text: String? = null,
    val timedOut: Boolean = false,
    /** Present for [TurnStatus.REJECTED] / [TurnStatus.ERROR]: why, verbatim. */
    val error: String? = null,
)
