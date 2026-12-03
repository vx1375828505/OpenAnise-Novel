package com.ai.assistance.quro.agent.runtime

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * S0 persistent runtime, table 1 of 5: the agent roster.
 *
 * Mirrors [com.ai.assistance.quro.data.model.SubAgentDefinition] one-for-one.
 * S0 only creates the table; the config blob remains the source of truth until
 * a later stage decides how the roster is synced into rows.
 */
@Entity(
    tableName = "agents",
    indices = [
        Index(value = ["name"], name = "index_agents_name"),
    ],
)
data class AgentEntity(
    @PrimaryKey val id: String,
    val name: String,
    val description: String,
    val instructions: String,
    @ColumnInfo(name = "model_group_id") val modelGroupId: String? = null,
    @ColumnInfo(name = "thinking_level_override") val thinkingLevelOverride: String? = null,
    /** 1 = built-in (not editable/deletable); stored as INTEGER, not BOOLEAN. */
    @ColumnInfo(name = "is_built_in") val isBuiltIn: Int = 0,
    @ColumnInfo(name = "sort_order") val sortOrder: Int = 0,
    // ── S2 roster ────────────────────────────────────────────────────────
    /** Free-form role used by the supervisor when reporting (helper/planner/…). */
    @ColumnInfo(name = "role", defaultValue = "'helper'") val role: String = "helper",
    /** JSON array of capability strings; the model-facing roster reads it as-is. */
    @ColumnInfo(name = "capabilities", defaultValue = "'[]'") val capabilities: String = "[]",
    /** Session that hosts this agent; the resident pool is keyed by it. */
    @ColumnInfo(name = "home_session_id") val homeSessionId: String? = null,
    /** idle / running / degraded / stopped / failed — see AgentLifecyclePolicy. */
    @ColumnInfo(name = "state", defaultValue = "'idle'") val state: String = "idle",
    /** Last time the supervisor saw this agent healthy (epoch millis). */
    @ColumnInfo(name = "heartbeat_at") val heartbeatAt: Long? = null,
    @ColumnInfo(name = "restart_count", defaultValue = "0") val restartCount: Int = 0,
    /** 1 = resident pool: never evicted by LRU and never idle-stopped. */
    @ColumnInfo(name = "resident", defaultValue = "0") val resident: Int = 0,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)
