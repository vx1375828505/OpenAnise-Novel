package com.ai.assistance.quro.agent.runtime

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * S1 durable bus outbox. One row per envelope, written BEFORE any delivery
 * attempt, so a process kill between "emit" and "consume" leaves the message
 * recoverable instead of lost.
 *
 * Delivery is at-least-once: a row stays `pending` until a consumer accepts it,
 * then becomes `delivered`. After [maxAttempts] failed attempts it becomes
 * `dead` and is queryable via [AgentBus.deadLetters]. Consumers de-duplicate on
 * `msg_id` through [AgentBusInboxEntity], so a retry never runs a side effect
 * twice.
 */
@Entity(
    tableName = "agent_bus_outbox",
    indices = [
        Index("correlation_id"),
        Index("state"),
        Index("to_agent"),
        Index(value = ["state", "created_at"]),
    ],
)
data class AgentBusOutboxEntity(
    @PrimaryKey
    @ColumnInfo("msg_id") val msgId: String,
    @ColumnInfo("correlation_id") val correlationId: String,
    @ColumnInfo("from_agent") val fromAgent: String,
    @ColumnInfo("to_agent") val toAgent: String,
    @ColumnInfo("task_id") val taskId: String?,
    @ColumnInfo("kind") val kind: String,
    @ColumnInfo("payload_json") val payloadJson: String,
    /** pending | delivered | dead */
    @ColumnInfo("state") val state: String,
    @ColumnInfo("attempts") val attempts: Int,
    @ColumnInfo("max_attempts") val maxAttempts: Int,
    @ColumnInfo("last_error") val lastError: String?,
    @ColumnInfo("created_at") val createdAt: Long,
    @ColumnInfo("updated_at") val updatedAt: Long,
    @ColumnInfo("delivered_at") val deliveredAt: Long?,
    /** S5: trace carried bus → turn → checkpoint. */
    @ColumnInfo("trace_id") val traceId: String? = null,
)

/**
 * Consumer-side de-duplication ledger. The composite primary key is the
 * idempotency contract: an INSERT that conflicts means this consumer already
 * ran for this envelope, so the side effect is skipped on redelivery.
 */
@Entity(
    tableName = "agent_bus_inbox",
    primaryKeys = ["msg_id", "consumer"],
)
data class AgentBusInboxEntity(
    @ColumnInfo("msg_id") val msgId: String,
    @ColumnInfo("consumer") val consumer: String,
    @ColumnInfo("consumed_at") val consumedAt: Long,
)
