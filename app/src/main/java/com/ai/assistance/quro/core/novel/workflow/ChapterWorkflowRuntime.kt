package com.ai.assistance.quro.core.novel.workflow

import com.ai.assistance.quro.agent.runtime.CheckpointManager
import com.ai.assistance.quro.agent.runtime.CheckpointStore
import java.io.File

/**
 * S4 wiring point: one workflow store + checkpoint manager rooted at the
 * app's private `filesDir`. Installed during app start; the runner is created
 * by whoever has an [com.ai.assistance.quro.agent.runtime.AgentTurnDriver]
 * (the UI layer), keeping this package free of Android imports.
 */
object ChapterWorkflowRuntime {

    @Volatile private var store: WorkflowStore? = null
    @Volatile private var checkpoints: CheckpointManager? = null
    @Volatile private var root: File? = null

    fun install(filesDir: File, checkpointStore: CheckpointStore) {
        root = filesDir
        store = WorkflowStore(filesDir)
        checkpoints = CheckpointManager(checkpointStore)
    }

    fun storeOrNull(): WorkflowStore? = store

    fun checkpointsOrNull(): CheckpointManager? = checkpoints

    fun runner(
        turns: WorkflowTurnRunner,
        sink: ChapterSink = FileChapterSink(requireNotNull(root) { "ChapterWorkflowRuntime not installed" }),
        materials: MaterialSource = EmptyMaterialSource,
        config: WorkflowRunConfig = WorkflowRunConfig(),
    ): ChapterWorkflowRunner {
        val s = requireNotNull(store) { "ChapterWorkflowRuntime not installed" }
        val c = requireNotNull(checkpoints) { "ChapterWorkflowRuntime not installed" }
        return ChapterWorkflowRunner(s, c, turns, sink, materials, config)
    }
}
