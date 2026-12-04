package com.ai.assistance.quro.agent.runtime

import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * S5 observability: turn latency (P50/P95), failure rate, token counters, and
 * the async event writer used by the supervisor / P2P guard.
 *
 * Counters are process-local and bounded (last 1000 latencies) — this is an
 * operator view, not billing. Events land in `agent_events` with the trace id,
 * which is the same id carried by bus envelopes and checkpoints.
 */
object AgentObservability {

    private const val MAX_SAMPLES = 1000

    @Volatile private var dao: AgentRuntimeDao? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    private val latencies = ArrayDeque<Long>()
    private var turns = 0L
    private var failedTurns = 0L
    private var tokenInput = 0L
    private var tokenOutput = 0L

    data class Snapshot(
        val turnLatencyP50Ms: Long,
        val turnLatencyP95Ms: Long,
        val turns: Long,
        val failedTurns: Long,
        val failureRate: Double,
        val tokenInput: Long,
        val tokenOutput: Long,
    )

    fun install(target: AgentRuntimeDao) {
        dao = target
    }

    fun recordTurn(latencyMs: Long, ok: Boolean) {
        synchronized(lock) {
            latencies.addLast(latencyMs.coerceAtLeast(0))
            while (latencies.size > MAX_SAMPLES) latencies.removeFirst()
            turns += 1
            if (!ok) failedTurns += 1
        }
    }

    fun recordTokens(input: Long, output: Long) {
        if (input <= 0 && output <= 0) return
        synchronized(lock) {
            tokenInput += input.coerceAtLeast(0)
            tokenOutput += output.coerceAtLeast(0)
        }
    }

    fun snapshot(): Snapshot = synchronized(lock) {
        val sorted = latencies.sorted()
        fun pct(p: Int): Long =
            if (sorted.isEmpty()) 0L else sorted[((sorted.size - 1) * p / 100).coerceIn(0, sorted.lastIndex)]
        Snapshot(
            turnLatencyP50Ms = pct(50),
            turnLatencyP95Ms = pct(95),
            turns = turns,
            failedTurns = failedTurns,
            failureRate = if (turns == 0L) 0.0 else failedTurns.toDouble() / turns,
            tokenInput = tokenInput,
            tokenOutput = tokenOutput,
        )
    }

    fun reset() = synchronized(lock) {
        latencies.clear()
        turns = 0
        failedTurns = 0
        tokenInput = 0
        tokenOutput = 0
    }

    /** Fire-and-forget `agent_events` row; no-op before app startup installs a DAO. */
    fun event(
        type: String,
        traceId: String?,
        taskId: String? = null,
        payload: JSONObject = JSONObject(),
    ) {
        val target = dao ?: return
        val now = System.currentTimeMillis()
        scope.launch {
            runCatching {
                target.insertEvent(
                    AgentEventEntity(
                        id = UUID.randomUUID().toString(),
                        taskId = taskId ?: "",
                        correlationId = traceId,
                        type = type,
                        payloadJson = payload.put("trace_id", traceId ?: JSONObject.NULL).toString(),
                        createdAt = now,
                    ),
                )
            }
        }
    }

    suspend fun deadLetterCount(): Int = dao?.deadLetterCount() ?: 0

    suspend fun recentEvents(limit: Int): List<AgentEventEntity> =
        dao?.recentEvents(limit.coerceIn(1, 500)).orEmpty()
}
