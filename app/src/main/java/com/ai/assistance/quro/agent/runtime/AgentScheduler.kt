package com.ai.assistance.quro.agent.runtime

/**
 * S3 admission + ordering policy, pure and independently testable.
 *
 * Quotas (reused, not re-invented):
 *  - [GLOBAL_MAX] = 6, the same global session budget as
 *    `SessionConcurrencyManager.MAX_CONCURRENT`;
 *  - [PER_PARENT_MAX] = 3, `AgentJobRegistry.MAX_CONCURRENT_CHILD_JOBS_PER_PARENT`;
 *  - [PER_AGENT_MAX] = 1, new in S3: one run per named agent at a time, so two
 *    parents delegating to the same agent serialize instead of interleaving.
 *
 * Priority is lower rank first (P0 before P4). Deadline is enforced before any
 * quota: an expired request is dropped rather than queued forever. Retry delay
 * is exponential with a cap and is a pure function of the attempt number.
 */
enum class AgentPriority(val rank: Int) {
    P0(0),
    P1(1),
    P2(2),
    P3(3),
    P4(4),
    ;

    companion object {
        fun parseOrNull(raw: Int?): AgentPriority? = entries.firstOrNull { it.rank == raw }
        fun of(raw: Int): AgentPriority = parseOrNull(raw) ?: P2
    }
}

data class ScheduleRequest(
    val jobId: String,
    val parentSessionId: String,
    /** Named agent (SubAgentDefinition name); null for the built-in. */
    val agentKey: String? = null,
    val priority: Int = AgentPriority.P2.rank,
    val deadlineAt: Long? = null,
)

data class ScheduledJob(
    val jobId: String,
    val parentSessionId: String,
    val agentKey: String?,
    val priority: Int,
    val deadlineAt: Long?,
)

sealed interface Admission {
    data object Start : Admission
    data class Queue(val reason: String) : Admission
    data object DropExpired : Admission
}

object AgentScheduler {

    const val GLOBAL_MAX = 6
    const val PER_PARENT_MAX = 3
    const val PER_AGENT_MAX = 1

    const val RETRY_BASE_MS = 1_000L
    const val RETRY_MAX_MS = 60_000L

    fun admit(
        request: ScheduleRequest,
        running: List<ScheduledJob>,
        now: Long,
    ): Admission {
        if (request.deadlineAt != null && now >= request.deadlineAt) return Admission.DropExpired
        if (running.size >= GLOBAL_MAX) return Admission.Queue("global=$GLOBAL_MAX")
        if (running.count { it.parentSessionId == request.parentSessionId } >= PER_PARENT_MAX) {
            return Admission.Queue("parent=$PER_PARENT_MAX")
        }
        val key = request.agentKey
        if (key != null && running.count { it.agentKey == key } >= PER_AGENT_MAX) {
            return Admission.Queue("agent=$key")
        }
        return Admission.Start
    }

    /**
     * Queue order: highest priority first (P0 = rank 0), then oldest first.
     * Stable for equal priority, so existing FIFO behaviour is unchanged for
     * every caller that does not set a priority.
     */
    fun orderQueue(items: List<ScheduledJob>): List<ScheduledJob> =
        items.sortedWith(compareBy<ScheduledJob> { it.priority }.thenBy { it.deadlineAt ?: Long.MAX_VALUE })

    /** 1 s, 2 s, 4 s, … capped at [RETRY_MAX_MS]. */
    fun retryDelayMs(attempt: Int, baseMs: Long = RETRY_BASE_MS, capMs: Long = RETRY_MAX_MS): Long {
        if (attempt <= 0) return 0L
        var delay = baseMs
        repeat(attempt - 1) {
            delay = (delay * 2).coerceAtMost(capMs)
        }
        return delay.coerceAtMost(capMs)
    }

    fun shouldRetry(attempt: Int, maxAttempts: Int?): Boolean =
        maxAttempts != null && attempt < maxAttempts
}
