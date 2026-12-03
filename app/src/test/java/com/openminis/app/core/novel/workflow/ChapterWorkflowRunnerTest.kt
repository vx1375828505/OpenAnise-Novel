package com.openminis.app.core.novel.workflow

import com.ai.assistance.quro.agent.runtime.AgentCheckpointEntity
import com.ai.assistance.quro.agent.runtime.CheckpointManager
import com.ai.assistance.quro.agent.runtime.CheckpointStore
import com.ai.assistance.quro.agent.runtime.TurnResult
import com.ai.assistance.quro.agent.runtime.TurnStatus
import com.ai.assistance.quro.core.novel.NovelChapterStatus
import com.ai.assistance.quro.core.novel.workflow.ChapterOutline
import com.ai.assistance.quro.core.novel.workflow.ChapterWorkflowPhase
import com.ai.assistance.quro.core.novel.workflow.ChapterWorkflowRequest
import com.ai.assistance.quro.core.novel.workflow.ChapterWorkflowRunner
import com.ai.assistance.quro.core.novel.workflow.ChapterWorkflowState
import com.ai.assistance.quro.core.novel.workflow.ChapterSink
import com.ai.assistance.quro.core.novel.workflow.DeliveryResult
import com.ai.assistance.quro.core.novel.workflow.MaterialCollection
import com.ai.assistance.quro.core.novel.workflow.OutlineScene
import com.ai.assistance.quro.core.novel.workflow.PhaseRecordStatus
import com.ai.assistance.quro.core.novel.workflow.RequirementAnalysis
import com.ai.assistance.quro.core.novel.workflow.WorkflowPhaseRecord
import com.ai.assistance.quro.core.novel.workflow.WorkflowRunConfig
import com.ai.assistance.quro.core.novel.workflow.WorkflowRunStatus
import com.ai.assistance.quro.core.novel.workflow.WorkflowStore
import com.ai.assistance.quro.core.novel.workflow.WorkflowTurnRunner
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterWorkflowRunnerTest {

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

    private class FakeTurns : WorkflowTurnRunner {
        val phases = mutableListOf<String>()
        override suspend fun run(agentId: String, prompt: String): TurnResult {
            val phase = prompt.lineSequence().first().removePrefix("PHASE:")
            phases += phase
            val text = when (phase) {
                "requirement" ->
                    """{"chapter_goal":"雨夜反杀","core_events":["追击"],"key_characters":["林"],"shuangdian":"反杀","constraints":[],"target_words":2000}"""
                "outline" ->
                    """{"scenes":[{"goal":"逃","conflict":"堵","hook":"刀光","summary":"巷战"}]}"""
                "draft" -> """{"content":"雨砸在瓦上，林一步踏进水洼。"}"""
                "review" -> """{"passed":true,"summary":"节奏可以","issues":[]}"""
                "polish" -> """{"content":"雨砸在瓦上，林一步踏进水洼，刀光贴着脸掠过。","changes":["补刀光"]}"""
                else -> "{}"
            }
            return TurnResult(TurnStatus.COMPLETED, text)
        }
    }

    private class FakeSink : ChapterSink {
        data class Write(val workId: String, val chapterId: String, val title: String, val content: String)
        val writes = mutableListOf<Write>()
        override fun write(workId: String, chapterId: String, title: String, content: String): DeliveryResult {
            writes += Write(workId, chapterId, title, content)
            return DeliveryResult(chapterId, title, content.length, createdChapter = writes.size == 1)
        }
    }

    private fun runner(
        store: WorkflowStore,
        checkpoints: MemoryStore,
        turns: FakeTurns,
        sink: FakeSink,
    ) = ChapterWorkflowRunner(
        store = store,
        checkpoints = CheckpointManager(checkpoints),
        turns = turns,
        sink = sink,
        config = WorkflowRunConfig(maxPhaseAttempts = 1, retryBaseMs = 1, minDraftChars = 1),
        clock = { 1_000L },
    )

    private fun request() = ChapterWorkflowRequest(
        workId = "w1",
        volumeId = "v1",
        requirement = "雨夜追杀反杀",
        targetWords = 2_000,
    )

    @Test
    fun `start drives all seven phases writes one chapter and phase checkpoints`() =
        kotlinx.coroutines.runBlocking {
            val root = Files.createTempDirectory("wf-run").toFile()
            val store = WorkflowStore(root)
            val checkpoints = MemoryStore()
            val sink = FakeSink()
            val turns = FakeTurns()
            val state = runner(store, checkpoints, turns, sink).start(request())

            assertEquals(WorkflowRunStatus.COMPLETED, state.status)
            assertTrue(state.phaseRecords.all { it.status == PhaseRecordStatus.COMPLETED })
            assertEquals(1, sink.writes.size)
            assertEquals("雨砸在瓦上，林一步踏进水洼，刀光贴着脸掠过。", sink.writes.single().content)
            assertEquals(7, checkpoints.rows.size)
            assertTrue(checkpoints.rows.values.all { it.kind == CheckpointManager.KIND_PHASE })
            assertTrue(store.fileFor(state.workflowId).isFile)
        }

    @Test
    fun `resuming a completed workflow does not write a second chapter`() =
        kotlinx.coroutines.runBlocking {
            val root = Files.createTempDirectory("wf-resume-done").toFile()
            val store = WorkflowStore(root)
            val checkpoints = MemoryStore()
            val sink = FakeSink()
            val turns = FakeTurns()
            val runner = runner(store, checkpoints, turns, sink)
            val state = runner.start(request())
            assertEquals(1, sink.writes.size)

            val resumed = runner.resume(state.workflowId)
            assertEquals(WorkflowRunStatus.COMPLETED, resumed.status)
            assertEquals(1, sink.writes.size)
        }

    @Test
    fun `resume continues at the first unfinished phase`() = kotlinx.coroutines.runBlocking {
        val root = Files.createTempDirectory("wf-resume-mid").toFile()
        val store = WorkflowStore(root)
        val checkpoints = MemoryStore()
        val sink = FakeSink()
        val turns = FakeTurns()
        val runner = runner(store, checkpoints, turns, sink)

        val base = runner.start(request())
        val outline = ChapterOutline(
            chapter = runner.chapterRef(base, NovelChapterStatus.DRAFT),
            scenes = listOf(OutlineScene("逃", "堵", "刀光", "巷战")),
        )
        val partial = base.copy(
            status = WorkflowRunStatus.RUNNING,
            currentPhase = ChapterWorkflowPhase.CONTENT_WRITING,
            phaseRecords = base.phaseRecords.map {
                when (it.phase) {
                    ChapterWorkflowPhase.REQUIREMENT_ANALYSIS -> it.copy(
                        status = PhaseRecordStatus.COMPLETED,
                        output = RequirementAnalysis("雨夜反杀", listOf("追击"), listOf("林"), "反杀", emptyList(), 2_000),
                    )
                    ChapterWorkflowPhase.MATERIAL_COLLECTION -> it.copy(
                        status = PhaseRecordStatus.COMPLETED,
                        output = MaterialCollection(emptyList()),
                    )
                    ChapterWorkflowPhase.OUTLINE_GENERATION -> it.copy(
                        status = PhaseRecordStatus.COMPLETED,
                        output = outline,
                    )
                    ChapterWorkflowPhase.CONTENT_WRITING,
                    ChapterWorkflowPhase.SELF_REVIEW,
                    ChapterWorkflowPhase.POLISHING,
                    ChapterWorkflowPhase.DELIVERY -> it.copy(
                        status = PhaseRecordStatus.PENDING,
                        output = null,
                    )
                }
            },
            updatedAt = 2_000L,
        )
        store.save(partial)
        sink.writes.clear()
        turns.phases.clear()

        val resumed = runner.resume(partial.workflowId)
        assertEquals(WorkflowRunStatus.COMPLETED, resumed.status)
        assertEquals(listOf("draft", "review", "polish"), turns.phases)
        assertEquals(1, sink.writes.size)
        assertTrue(sink.writes.single().chapterId == runner.chapterRef(partial, NovelChapterStatus.COMPLETED).id)
    }
}
