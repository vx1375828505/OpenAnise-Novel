package com.ai.assistance.quro.agent.runtime

import java.util.UUID
import org.json.JSONObject

/** Minimal persistence seam so [CheckpointManager] is testable without Room. */
interface CheckpointStore {
    suspend fun saveCheckpoint(checkpoint: AgentCheckpointEntity)
    suspend fun latestCheckpoint(agentId: String, taskId: String): AgentCheckpointEntity?
    suspend fun checkpoints(agentId: String, taskId: String): List<AgentCheckpointEntity>
}

/**
 * S4 checkpointing, two granularities:
 *  - [KIND_TURN] — written by [CheckpointingTurnDriver] after every completed
 *    assistant turn;
 *  - [KIND_PHASE] — written by the workflow runner after every phase.
 *
 * The id is derived from `(agentId, taskId, seq)`, so saving the same logical
 * point twice replaces the row instead of appending a duplicate. `seq` is
 * monotonic per (agent, task): turn checkpoints use [nextSeq], phase
 * checkpoints use the phase's fixed order (also idempotent across resumes).
 */
class CheckpointManager(private val store: CheckpointStore) {

    suspend fun save(
        agentId: String,
        taskId: String,
        seq: Int,
        kind: String,
        payload: JSONObject,
        traceId: String? = null,
    ): AgentCheckpointEntity {
        val entity = AgentCheckpointEntity(
            id = newCheckpointId(agentId, taskId, seq),
            agentId = agentId,
            taskId = taskId,
            seq = seq,
            kind = kind,
            payloadJson = payload.toString(),
            createdAt = System.currentTimeMillis(),
            traceId = traceId,
        )
        store.saveCheckpoint(entity)
        return entity
    }

    suspend fun nextSeq(agentId: String, taskId: String): Int =
        (store.latestCheckpoint(agentId, taskId)?.seq ?: -1) + 1

    suspend fun latest(agentId: String, taskId: String): AgentCheckpointEntity? =
        store.latestCheckpoint(agentId, taskId)

    suspend fun list(agentId: String, taskId: String): List<AgentCheckpointEntity> =
        store.checkpoints(agentId, taskId)

    /**
     * Restore order is part of the contract:
     *  1. rebuild the roster (resident pool / states) so agent identities exist;
     *  2. load the latest checkpoint state into the caller;
     *  3. replay every bus envelope the previous process did not ACK.
     */
    suspend fun restore(
        agentId: String,
        taskId: String,
        loadState: (AgentCheckpointEntity) -> Unit,
        replayUnacked: suspend () -> Unit = { AgentBus.resumePending() },
    ): AgentCheckpointEntity? {
        AgentDirectory.refreshResidents()
        val checkpoint = store.latestCheckpoint(agentId, taskId)
        if (checkpoint != null) loadState(checkpoint)
        replayUnacked()
        return checkpoint
    }

    fun key(agentId: String, taskId: String, seq: Int): String = "$agentId\u0000$taskId\u0000$seq"

    companion object {
        const val KIND_TURN = "loop_turn"
        const val KIND_PHASE = "workflow_phase"

        fun newCheckpointId(agentId: String, taskId: String, seq: Int): String =
            UUID.nameUUIDFromBytes("$agentId\u0000$taskId\u0000$seq".toByteArray()).toString()
    }
}

/**
 * Decorator that turns any [AgentTurnDriver] into a turn-level checkpoint
 * producer: a COMPLETED turn is persisted before the result is returned, so a
 * crash loses at most the turn currently in flight.
 */
class CheckpointingTurnDriver(
    private val delegate: AgentTurnDriver,
    private val checkpoints: CheckpointManager,
    private val taskId: String,
) : AgentTurnDriver {
    override suspend fun runTurn(agentId: String, prompt: String, ctx: TurnContext): TurnResult {
        val started = System.nanoTime()
        val result = delegate.runTurn(agentId, prompt, ctx)
        val ok = result.status == TurnStatus.COMPLETED
        AgentObservability.recordTurn((System.nanoTime() - started) / 1_000_000, ok)
        if (ok) {
            val seq = checkpoints.nextSeq(agentId, taskId)
            checkpoints.save(
                agentId = agentId,
                taskId = taskId,
                seq = seq,
                kind = CheckpointManager.KIND_TURN,
                payload = JSONObject()
                    .put("prompt", SharedContextDigest.compress(prompt))
                    .put("status", result.status.wire)
                    .put("text", result.text?.take(MAX_TURN_TEXT)),
                traceId = ctx.traceId,
            )
        } else {
            AgentObservability.event(
                type = "agent.turn_failed",
                traceId = ctx.traceId,
                taskId = taskId,
                payload = JSONObject().put("status", result.status.wire).put("error", result.error),
            )
        }
        return result
    }

    private companion object {
        const val MAX_TURN_TEXT = 20_000
    }
}
