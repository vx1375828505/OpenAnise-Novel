package com.ai.assistance.quro.agent.runtime

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/**
 * S0 persistent runtime DAO.
 *
 * Write-only on purpose. S0's contract is "the tables exist and reflect the
 * in-memory registry"; no screen or loop reads them yet, so exposing read
 * queries now would invite callers to depend on a shape the later stages will
 * still change.
 *
 * All methods are suspending and therefore run off the main thread via Room's
 * own executor; [AgentTaskPersistence] serializes its calls on one thread so
 * the register → running → finish sequence cannot be reordered.
 */
@Dao
interface AgentRuntimeDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAgent(agent: AgentEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTask(task: AgentTaskEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessage(message: AgentMessageEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertCheckpoint(checkpoint: AgentCheckpointEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEvent(event: AgentEventEntity)

    // ── S1 durable bus ──────────────────────────────────────────────────

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBusOutbox(row: AgentBusOutboxEntity)

    /**
     * Returns the new row id, or -1 when (msg_id, consumer) already exists.
     * Room returns -1 for a conflict with [OnConflictStrategy.IGNORE].
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun claimBusInbox(row: AgentBusInboxEntity): Long

    /** Undo a claim whose side effect failed, so the retry can claim again. */
    @Query("DELETE FROM agent_bus_inbox WHERE msg_id = :msgId AND consumer = :consumer")
    suspend fun releaseBusInbox(msgId: String, consumer: String)

    @Query("SELECT * FROM agent_bus_outbox WHERE state = 'pending' ORDER BY created_at ASC")
    suspend fun pendingBusOutbox(): List<AgentBusOutboxEntity>

    @Query("SELECT * FROM agent_bus_outbox WHERE msg_id = :msgId LIMIT 1")
    suspend fun busOutbox(msgId: String): AgentBusOutboxEntity?

    @Query("SELECT * FROM agent_bus_outbox WHERE state = 'dead' ORDER BY updated_at DESC LIMIT :limit")
    suspend fun deadLetterBus(limit: Int): List<AgentBusOutboxEntity>

    @Query(
        "UPDATE agent_bus_outbox SET state = :state, attempts = :attempts, " +
            "last_error = :lastError, updated_at = :now, delivered_at = :deliveredAt " +
            "WHERE msg_id = :msgId",
    )
    suspend fun updateBusState(
        msgId: String,
        state: String,
        attempts: Int,
        lastError: String?,
        now: Long,
        deliveredAt: Long?,
    )
}
