package com.ai.assistance.quro.agent.runtime

import com.ai.assistance.quro.logging.AppLogger
import com.ai.assistance.quro.service.SessionActivityTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * S2 supervisor: one tick every [TICK_MS], driven by the existing
 * `AgentForegroundService` (no new service, no new process).
 *
 * Each tick reads the roster, asks [AgentLifecyclePolicy] what should happen to
 * each row, and writes the transition plus an `agent_events` row through
 * [AgentDirectory]. Liveness is "the agent's home session is processing"
 * ([SessionActivityTracker.activeSessions]); a resident agent with no such
 * evidence for three ticks is degraded and then restarted with the policy's
 * exponential backoff.
 */
object AgentSupervisor {

    private const val TAG = "AgentSupervisor"
    const val TICK_MS = 30_000L

    private val policy = AgentLifecyclePolicy(tickMs = TICK_MS)

    @Volatile private var ticker: Job? = null

    /** Idempotent: a re-created service adopts the existing ticker instead of doubling it. */
    fun attach(scope: CoroutineScope) {
        if (ticker?.isActive == true) return
        ticker = scope.launch {
            AppLogger.info(TAG, "attached (tick=${TICK_MS}ms, stale=${policy.staleMs}ms)")
            while (isActive) {
                runCatching { tick(System.currentTimeMillis()) }
                    .onFailure { AppLogger.warning(TAG, "tick failed: ${it.message}") }
                delay(TICK_MS)
            }
        }
    }

    fun detach() {
        ticker?.cancel()
        ticker = null
        AppLogger.info(TAG, "detached")
    }

    /** Visible for tests / diagnostics: one full pass over the roster. */
    suspend fun tick(
        now: Long,
        activeSessions: Set<String> = SessionActivityTracker.activeSessions.value,
    ) {
        val target = AgentDirectory.daoOrNull() ?: return
        for (row in target.agents()) {
            val processing = row.homeSessionId != null && row.homeSessionId in activeSessions
            val decision = policy.evaluate(
                AgentRuntimeSnapshot(
                    id = row.id,
                    state = row.state,
                    heartbeatAt = row.heartbeatAt,
                    restartCount = row.restartCount,
                    resident = row.resident == 1,
                    homeSessionId = row.homeSessionId,
                ),
                now = now,
                homeSessionProcessing = processing,
            )
            AgentDirectory.apply(row, decision, now)
        }
    }
}
