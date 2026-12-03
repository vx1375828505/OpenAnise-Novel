package com.openminis.app.core.novel.workflow

import com.ai.assistance.quro.core.novel.workflow.ChapterWorkflowPhase
import com.ai.assistance.quro.core.novel.workflow.ChapterWorkflowRequest
import com.ai.assistance.quro.core.novel.workflow.ChapterWorkflowState
import com.ai.assistance.quro.core.novel.workflow.PhaseRecordStatus
import com.ai.assistance.quro.core.novel.workflow.WorkflowError
import com.ai.assistance.quro.core.novel.workflow.WorkflowException
import com.ai.assistance.quro.core.novel.workflow.WorkflowPhaseRecord
import com.ai.assistance.quro.core.novel.workflow.WorkflowRunStatus
import com.ai.assistance.quro.core.novel.workflow.WorkflowStore
import java.nio.file.Files
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowStoreTest {

    private fun state(id: String = "wf-1"): ChapterWorkflowState {
        val request = ChapterWorkflowRequest(
            workId = "w1",
            volumeId = "v1",
            requirement = "雨夜追杀",
            targetWords = 2_000,
        )
        return ChapterWorkflowState(
            workflowId = id,
            workId = "w1",
            volumeId = "v1",
            chapterId = "ch1",
            request = request,
            status = WorkflowRunStatus.RUNNING,
            currentPhase = ChapterWorkflowPhase.REQUIREMENT_ANALYSIS,
            phaseRecords = ChapterWorkflowPhase.LINEAR_FLOW.map {
                WorkflowPhaseRecord(it, PhaseRecordStatus.PENDING)
            },
            createdAt = 1L,
            updatedAt = 2L,
        )
    }

    @Test
    fun `save and load round trip under novel workflows`() {
        val root = Files.createTempDirectory("wf-store").toFile()
        val store = WorkflowStore(root)
        store.save(state())
        assertTrue(store.fileFor("wf-1").isFile)
        assertTrue(store.fileFor("wf-1").path.endsWith("novel/workflows/wf-1.json"))
        assertEquals(state(), store.load("wf-1"))
        assertEquals(1, store.list().size)
    }

    @Test
    fun `missing phase record self heals to pending on load`() {
        val root = Files.createTempDirectory("wf-heal").toFile()
        val store = WorkflowStore(root)
        store.save(state())
        val json = org.json.JSONObject(store.fileFor("wf-1").readText())
        val kept = JSONArray()
        val records = json.getJSONArray("phase_records")
        for (i in 0 until records.length() - 1) kept.put(records.getJSONObject(i))
        json.put("phase_records", kept)
        store.fileFor("wf-1").writeText(json.toString())

        val loaded = store.load("wf-1")!!
        assertEquals(ChapterWorkflowPhase.LINEAR_FLOW.size, loaded.phaseRecords.size)
        assertEquals(
            PhaseRecordStatus.PENDING,
            loaded.recordOf(ChapterWorkflowPhase.DELIVERY).status,
        )
    }

    @Test
    fun `malformed json is an error not an empty workflow`() {
        val root = Files.createTempDirectory("wf-bad").toFile()
        val store = WorkflowStore(root)
        store.dir.mkdirs()
        store.fileFor("wf-1").writeText("{not json")
        val e = runCatching { store.load("wf-1") }.exceptionOrNull()
        assertTrue(e is WorkflowException)
        assertEquals(WorkflowError.VALIDATION_FAILED, (e as WorkflowException).error)
    }

    @Test
    fun `future state version is rejected`() {
        val root = Files.createTempDirectory("wf-future").toFile()
        val store = WorkflowStore(root)
        store.save(state())
        val json = org.json.JSONObject(store.fileFor("wf-1").readText()).put("version", 999)
        store.fileFor("wf-1").writeText(json.toString())
        val e = runCatching { store.load("wf-1") }.exceptionOrNull()
        assertTrue(e is WorkflowException)
    }

    @Test
    fun `no file means no workflow`() {
        val store = WorkflowStore(Files.createTempDirectory("wf-empty").toFile())
        assertNull(store.load("missing"))
    }
}
