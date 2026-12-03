package com.openminis.app.core.novel.workflow

import com.ai.assistance.quro.agent.runtime.CheckpointManager
import com.ai.assistance.quro.agent.runtime.CheckpointStore
import com.ai.assistance.quro.agent.runtime.AgentCheckpointEntity
import com.ai.assistance.quro.agent.runtime.CheckpointingTurnDriver
import com.ai.assistance.quro.core.novel.workflow.ChapterWorkflowPhase
import com.ai.assistance.quro.core.novel.workflow.ChapterWorkflowRequest
import com.ai.assistance.quro.core.novel.workflow.ChapterWorkflowState
import com.ai.assistance.quro.core.novel.workflow.PhaseRecordStatus
import com.ai.assistance.quro.core.novel.workflow.WorkflowPhaseRecord
import com.ai.assistance.quro.core.novel.workflow.WorkflowRunStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class CheckpointManagerIdempotencyTest {

    private class MemoryStore : CheckpointStore {
        val rows = LinkedHashMap<String, AgentCheckpointEntity>()
        override suspend fun saveCheckpoint(checkpoint: AgentCheckpointEntity) {
            rows[checkpoint.id] = checkpoint
        }
        override suspend fun latestCheckpoint(agentId: String, taskId: String) =
            rows.values.filter { it.agentId == agentId && it.taskId == taskId }.maxByOrNull { it.seq }
        override suspend fun checkpoints(agentId: String, taskId: String) =
            rows.values.filter { it.agentId == agentId && it.taskId == taskId }.sortedBy { it.seq }
    }

    @Test
    fun `same agent task seq replaces instead of appending`() = kotlinx.coroutines.runBlocking {
        val store = MemoryStore()
        val manager = CheckpointManager(store)
        manager.save("agent", "task", 0, CheckpointManager.KIND_TURN, org.json.JSONObject().put("n", 1))
        manager.save("agent", "task", 0, CheckpointManager.KIND_TURN, org.json.JSONObject().put("n", 2))
        assertEquals(1, store.rows.size)
        assertEquals(2, org.json.JSONObject(manager.latest("agent", "task")!!.payloadJson).getInt("n"))
        assertEquals(1, manager.nextSeq("agent", "task"))
    }

    @Test
    fun `restore loads state before replaying unacked bus messages`() = kotlinx.coroutines.runBlocking {
        val store = MemoryStore()
        val manager = CheckpointManager(store)
        manager.save("agent", "task", 0, CheckpointManager.KIND_PHASE, org.json.JSONObject().put("s", 1))
        val order = mutableListOf<String>()
        manager.restore(
            agentId = "agent",
            taskId = "task",
            loadState = { order += "load:${it.seq}" },
            replayUnacked = { order += "replay" },
        )
        assertEquals(listOf("load:0", "replay"), order)
    }
}
