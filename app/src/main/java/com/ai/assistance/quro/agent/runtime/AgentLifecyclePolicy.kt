package com.ai.assistance.quro.agent.runtime

/**
 * S2 resident-agent lifecycle.
 *
 * Pure decision logic, no Android/Room/coroutine imports: [AgentSupervisor]
 * feeds it rows from `agents` and writes the resulting state back, while unit
 * tests drive it with a fake clock and assert the 5 s / 30 s / 2 min / 10 min
 * restart spacing exactly.
 *
 * Timing model:
 *  - a RESIDENT agent in `running` is expected to be seen by the supervisor.
 *    Its `heartbeat_at` is refreshed on every tick where its home session is
 *    processing; when the heartbeat is older than [staleMs] it becomes
 *    `degraded`.
 *  - a degraded agent is restarted at
 *    `heartbeat_at + staleMs + backoff(restartCount)`. The heartbeat is NOT
 *    moved on restart, so consecutive attempts keep the exponential spacing
 *    even though ticks arrive every 30 s.
 *  - the sixth degradation (five restarts already spent) becomes `failed`.
 *  - a NON-resident agent that has been idle for [idleStopMs] is `stopped`.
 *    Stopping only changes the state: its session and checkpoints stay.
 */
enum class AgentState(val wire: String) {
    IDLE("idle"),
    RUNNING("running"),
    DEGRADED("degraded"),
    STOPPED("stopped"),
    FAILED("failed"),
    ;

    companion object {
        fun parseOrNull(raw: String?): AgentState? = entries.firstOrNull { it.wire == raw }
    }
}

data class AgentRuntimeSnapshot(
    val id: String,
    val state: String,
    val heartbeatAt: Long?,
    val restartCount: Int,
    val resident: Boolean,
    val homeSessionId: String?,
)

sealed interface AgentDecision {
    data object None : AgentDecision
    data class Heartbeat(
        val at: Long,
        /** State to persist with the heartbeat (RUNNING for residents). */
        val state: String = AgentState.RUNNING.wire,
    ) : AgentDecision
    data class Degraded(val staleMs: Long) : AgentDecision
    data class Restart(val restartCount: Int, val backoffMs: Long) : AgentDecision
    data class Failed(val reason: String) : AgentDecision
    data class StopIdle(val idleMs: Long) : AgentDecision
}

class AgentLifecyclePolicy(
    val tickMs: Long = 30_000L,
    val staleCycles: Int = 3,
    /** 5 s, 30 s, 2 min, 10 min — the last entry repeats if more attempts fit. */
    val backoffMs: List<Long> = listOf(5_000L, 30_000L, 120_000L, 600_000L),
    val maxRestarts: Int = 5,
    val idleStopMs: Long = 30 * 60_000L,
) {
    val staleMs: Long get() = tickMs * staleCycles

    fun backoffFor(restartCount: Int): Long =
        backoffMs.getOrElse(restartCount) { backoffMs.last() }

    fun evaluate(
        agent: AgentRuntimeSnapshot,
        now: Long,
        homeSessionProcessing: Boolean,
    ): AgentDecision {
        if (agent.resident) return evaluateResident(agent, now, homeSessionProcessing)
        return evaluateNonResident(agent, now, homeSessionProcessing)
    }

    private fun evaluateResident(
        agent: AgentRuntimeSnapshot,
        now: Long,
        processing: Boolean,
    ): AgentDecision = when (AgentState.parseOrNull(agent.state)) {
        AgentState.FAILED -> AgentDecision.None
        AgentState.RUNNING -> {
            val heartbeat = agent.heartbeatAt
            when {
                // The session is demonstrably alive: this tick IS the heartbeat.
                processing -> AgentDecision.Heartbeat(now)
                // Legacy/roster-sync row without a stamp: adopt it, don't punish it.
                heartbeat == null -> AgentDecision.Heartbeat(now)
                now - heartbeat < staleMs -> AgentDecision.None
                else -> AgentDecision.Degraded(now - heartbeat)
            }
        }
        AgentState.DEGRADED -> {
            val heartbeat = agent.heartbeatAt ?: return AgentDecision.None
            val due = heartbeat + staleMs + backoffFor(agent.restartCount)
            when {
                now < due -> AgentDecision.None
                agent.restartCount >= maxRestarts ->
                    AgentDecision.Failed("restart budget exhausted (${agent.restartCount})")
                else -> AgentDecision.Restart(
                    restartCount = agent.restartCount + 1,
                    backoffMs = backoffFor(agent.restartCount),
                )
            }
        }
        // Resident agents are never idle-stopped; an idle resident simply waits.
        AgentState.IDLE, AgentState.STOPPED, null -> AgentDecision.None
    }

    private fun evaluateNonResident(
        agent: AgentRuntimeSnapshot,
        now: Long,
        processing: Boolean,
    ): AgentDecision {
        // A working non-resident agent is not idle, whatever its stored state:
        // refreshing the heartbeat keeps the 30-minute clock anchored to the
        // last real activity instead of to roster sync.
        if (processing) return AgentDecision.Heartbeat(now, agent.state)
        if (AgentState.parseOrNull(agent.state) != AgentState.IDLE) return AgentDecision.None
        val heartbeat = agent.heartbeatAt ?: return AgentDecision.None
        val idle = now - heartbeat
        return if (idle >= idleStopMs) AgentDecision.StopIdle(idle) else AgentDecision.None
    }
}
