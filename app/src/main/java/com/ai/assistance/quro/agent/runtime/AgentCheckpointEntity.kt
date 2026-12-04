package com.ai.assistance.quro.agent.runtime

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * S0 persistent runtime, table 4 of 5: resumable checkpoints for a task.
 *
 * A checkpoint is an opaque, versioned payload (`payload_json`) tagged with a
 * `kind`, so later stages can add checkpoint shapes without a migration. `seq`
 * is the ordering within the task; the latest one is what a resumed run reads.
 */
@Entity(
    tableName = "agent_checkpoints",
    indices = [
        Index(value = ["task_id"], name = "index_agent_checkpoints_task_id"),
        Index(value = ["task_id", "seq"], name = "index_agent_checkpoints_task_id_seq"),
        Index(
            value = ["agent_id", "task_id", "seq"],
            name = "index_agent_checkpoints_agent_task_seq",
        ),
    ],
)
data class AgentCheckpointEntity(
    @PrimaryKey val id: String,
    /** S4: the agent identity; idempotency key is (agentId, taskId, seq). */
    @ColumnInfo(name = "agent_id", defaultValue = "''") val agentId: String = "",
    @ColumnInfo(name = "task_id") val taskId: String,
    val seq: Int,
    /** Checkpoint shape, e.g. loop_turn / tool_result / handoff. */
    val kind: String,
    @ColumnInfo(name = "payload_json") val payloadJson: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    /** S5: same trace as the bus envelope and the turn that produced it. */
    @ColumnInfo(name = "trace_id") val traceId: String? = null,
)
