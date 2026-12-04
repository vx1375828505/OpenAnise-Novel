package com.ai.assistance.quro.core.novel.workflow

import com.ai.assistance.quro.agent.runtime.AgentTurnDriver
import com.ai.assistance.quro.agent.runtime.CheckpointManager
import com.ai.assistance.quro.agent.runtime.SharedContextDigest
import com.ai.assistance.quro.agent.runtime.TurnContext
import com.ai.assistance.quro.agent.runtime.TurnResult
import com.ai.assistance.quro.agent.runtime.TurnStatus
import com.ai.assistance.quro.core.novel.NovelChapter
import com.ai.assistance.quro.core.novel.NovelChapterStatus
import com.ai.assistance.quro.core.novel.countWords
import java.io.File
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/** The one thing the runner needs from a turn: run a prompt and give a result. */
fun interface WorkflowTurnRunner {
    suspend fun run(agentId: String, prompt: String): TurnResult
}

/** Adapter from the S0 port to the workflow runner. */
class AgentTurnWorkflowRunner(
    private val driver: AgentTurnDriver,
    private val context: TurnContext,
    private val sessionId: String? = context.sessionId,
) : WorkflowTurnRunner {
    override suspend fun run(agentId: String, prompt: String): TurnResult =
        driver.runTurn(agentId, prompt, context.copy(sessionId = sessionId))
}

/** Where the final chapter text lands. Idempotent by (workId, chapterId). */
fun interface ChapterSink {
    fun write(workId: String, chapterId: String, title: String, content: String): DeliveryResult
}

/**
 * Default delivery sink: `{root}/novel/chapters/{workId}/{chapterId}.md`.
 *
 * The path is derived from the STABLE chapter id, not from the run, so a
 * restarted workflow overwrites the same file instead of creating a second
 * chapter. Returns `createdChapter=false` when the file already existed.
 */
class FileChapterSink(private val root: File) : ChapterSink {
    override fun write(
        workId: String,
        chapterId: String,
        title: String,
        content: String,
    ): DeliveryResult {
        val dir = File(root, "novel/chapters/${safe(workId)}")
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            throw WorkflowException(WorkflowError.DELIVERY_FAILED, "无法创建章节目录 ${dir.absolutePath}")
        }
        val file = File(dir, "${safe(chapterId)}.md")
        val created = !file.exists()
        val tmp = File(dir, "${file.name}.tmp")
        tmp.writeText(content)
        if (file.exists() && !file.delete()) {
            tmp.delete()
            throw WorkflowException(WorkflowError.DELIVERY_FAILED, "无法替换 ${file.name}")
        }
        if (!tmp.renameTo(file)) {
            tmp.delete()
            throw WorkflowException(WorkflowError.DELIVERY_FAILED, "无法提交 ${file.name}")
        }
        return DeliveryResult(
            chapterId = chapterId,
            chapterTitle = title,
            wordCount = countWords(content),
            createdChapter = created,
        )
    }

    private fun safe(id: String): String =
        id.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.ifBlank {
            throw WorkflowException(WorkflowError.VALIDATION_FAILED, "非法 id: $id")
        }
}

data class WorkflowRunConfig(
    val maxPhaseAttempts: Int = 2,
    val retryBaseMs: Long = 1_000L,
    /** Production can raise this; tests use a tiny body. */
    val minDraftChars: Int = 1,
)

/** No-material default: new books legitimately start empty (see MATERIAL_COLLECTION). */
object EmptyMaterialSource : MaterialSource {
    override fun list(workId: String, type: com.ai.assistance.quro.core.novel.asset.AssetType) = emptyList<com.ai.assistance.quro.core.novel.asset.NovelAsset>()
    override fun listAll(workId: String) = emptyList<com.ai.assistance.quro.core.novel.asset.NovelAsset>()
    override fun get(workId: String, type: com.ai.assistance.quro.core.novel.asset.AssetType, id: String) = null
    override fun search(
        workId: String,
        keyword: String,
        type: com.ai.assistance.quro.core.novel.asset.AssetType?,
    ) = emptyList<com.ai.assistance.quro.core.novel.asset.NovelAsset>()
}

/**
 * S4 seven-phase runner.
 *
 * `start` creates + persists a state; `resume` reloads it (roster → latest
 * checkpoint → un-ACKed bus messages) and continues at the first phase that is
 * not COMPLETED/SKIPPED. Every phase result is written to the state file AND to
 * a phase checkpoint. DELIVERY is a pure sink write with a stable chapter id,
 * so resuming a completed workflow writes nothing.
 */
class ChapterWorkflowRunner(
    private val store: WorkflowStore,
    private val checkpoints: CheckpointManager,
    private val turns: WorkflowTurnRunner,
    private val sink: ChapterSink,
    private val materials: MaterialSource = EmptyMaterialSource,
    private val config: WorkflowRunConfig = WorkflowRunConfig(),
    private val clock: () -> Long = System::currentTimeMillis,
) {

    suspend fun start(request: ChapterWorkflowRequest): ChapterWorkflowState {
        val now = clock()
        val state = ChapterWorkflowState(
            workflowId = newWorkflowId(),
            workId = request.workId,
            volumeId = request.volumeId,
            chapterId = request.chapterId,
            request = request,
            status = WorkflowRunStatus.RUNNING,
            currentPhase = ChapterWorkflowPhase.REQUIREMENT_ANALYSIS,
            phaseRecords = ChapterWorkflowPhase.LINEAR_FLOW.map {
                WorkflowPhaseRecord(it, PhaseRecordStatus.PENDING, updatedAt = now)
            },
            createdAt = now,
            updatedAt = now,
        )
        store.save(state)
        return advance(state)
    }

    suspend fun resume(workflowId: String): ChapterWorkflowState {
        val stored = store.load(workflowId)
            ?: throw WorkflowException(WorkflowError.NOT_RESUMABLE, "找不到工作流 $workflowId 的状态文件")
        if (stored.status == WorkflowRunStatus.COMPLETED || stored.status == WorkflowRunStatus.CANCELLED) {
            return stored
        }
        // Contract order: roster → latest checkpoint → replay un-ACKed bus.
        var fromCheckpoint: ChapterWorkflowState? = null
        checkpoints.restore(
            agentId = stored.workflowId,
            taskId = taskKey(stored),
            loadState = { cp ->
                fromCheckpoint = runCatching {
                    ChapterWorkflowState.fromJson(JSONObject(cp.payloadJson))
                }.getOrNull()
            },
        )
        val state = fromCheckpoint
            ?.takeIf { it.updatedAt > stored.updatedAt && it.workflowId == stored.workflowId }
            ?: stored
        return advance(state)
    }

    private suspend fun advance(initial: ChapterWorkflowState): ChapterWorkflowState {
        var state = initial
        try {
            while (true) {
                val phase = ChapterWorkflowPhase.LINEAR_FLOW.firstOrNull {
                    val status = state.recordOf(it).status
                    status != PhaseRecordStatus.COMPLETED && status != PhaseRecordStatus.SKIPPED
                } ?: break
                val previous = state.recordOf(phase)
                state = state.copy(
                    status = WorkflowRunStatus.RUNNING,
                    currentPhase = phase,
                    updatedAt = clock(),
                    phaseRecords = state.phaseRecords.replace(
                        previous.copy(status = PhaseRecordStatus.RUNNING, attempts = previous.attempts + 1),
                    ),
                )
                store.save(state)

                val output = runPhaseWithRetry(state, phase)
                state = state.copy(
                    updatedAt = clock(),
                    phaseRecords = state.phaseRecords.replace(
                        state.recordOf(phase).copy(
                            status = PhaseRecordStatus.COMPLETED,
                            output = output,
                            error = null,
                        ),
                    ),
                )
                store.save(state)
                checkpoint(state, phase)
            }
            state = state.copy(
                status = WorkflowRunStatus.COMPLETED,
                currentPhase = ChapterWorkflowPhase.DELIVERY,
                updatedAt = clock(),
            )
            store.save(state)
            checkpoint(state, ChapterWorkflowPhase.DELIVERY)
            return state
        } catch (t: Throwable) {
            val failedPhase = state.currentPhase
            state = state.copy(
                status = WorkflowRunStatus.FAILED,
                updatedAt = clock(),
                phaseRecords = state.phaseRecords.replace(
                    state.recordOf(failedPhase).copy(
                        status = PhaseRecordStatus.FAILED,
                        error = t.message ?: t::class.java.simpleName,
                    ),
                ),
            )
            runCatching { store.save(state) }
            runCatching { checkpoint(state, failedPhase) }
            throw t
        }
    }

    private suspend fun runPhaseWithRetry(
        state: ChapterWorkflowState,
        phase: ChapterWorkflowPhase,
    ): PhaseOutput {
        var last: Throwable? = null
        for (attempt in 1..config.maxPhaseAttempts.coerceAtLeast(1)) {
            try {
                return runPhase(state, phase)
            } catch (t: Throwable) {
                last = t
                if (attempt < config.maxPhaseAttempts) {
                    delay(config.retryBaseMs * (1L shl (attempt - 1)))
                }
            }
        }
        throw WorkflowException(
            WorkflowError.ATTEMPTS_EXHAUSTED,
            "阶段 ${phase.key} 重试耗尽: ${last?.message}",
            last,
        )
    }

    private suspend fun runPhase(state: ChapterWorkflowState, phase: ChapterWorkflowPhase): PhaseOutput =
        when (phase) {
            ChapterWorkflowPhase.REQUIREMENT_ANALYSIS -> {
                val analysis = RequirementAnalysis.fromJson(callJson(state, phase))
                if (analysis.chapterGoal.isBlank()) {
                    throw WorkflowException(WorkflowError.VALIDATION_FAILED, "需求理解缺少 chapter_goal")
                }
                if (analysis.targetWords <= 0) analysis.copy(targetWords = state.request.targetWords) else analysis
            }
            ChapterWorkflowPhase.MATERIAL_COLLECTION ->
                MaterialCollection(materials.listAll(state.workId))
            ChapterWorkflowPhase.OUTLINE_GENERATION -> {
                val o = callJson(state, phase)
                val arr = o.optJSONArray("scenes") ?: JSONArray()
                if (arr.length() == 0) {
                    throw WorkflowException(WorkflowError.VALIDATION_FAILED, "细纲缺少 scenes")
                }
                val scenes = (0 until arr.length()).map {
                    val scene = runCatching { arr.getJSONObject(it) }.getOrElse {
                        throw WorkflowException(WorkflowError.PARSE_FAILED, "scenes[$it] 不是对象")
                    }
                    OutlineScene.fromJson(scene)
                }
                ChapterOutline(chapter = chapterRef(state, NovelChapterStatus.DRAFT), scenes = scenes)
            }
            ChapterWorkflowPhase.CONTENT_WRITING -> {
                val content = callJson(state, phase).optString("content", "").trim()
                if (content.length < config.minDraftChars) {
                    throw WorkflowException(WorkflowError.VALIDATION_FAILED, "正文过短（${content.length} 字符）")
                }
                ChapterDraft(chapter = chapterRef(state, NovelChapterStatus.DRAFT), content = content)
            }
            ChapterWorkflowPhase.SELF_REVIEW -> SelfReview.fromJson(callJson(state, phase))
            ChapterWorkflowPhase.POLISHING -> {
                val o = callJson(state, phase)
                val content = o.optString("content", "").trim()
                if (content.isBlank()) {
                    throw WorkflowException(WorkflowError.VALIDATION_FAILED, "润色结果为空")
                }
                PolishResult(content = content, changes = o.optStringArray("changes"))
            }
            ChapterWorkflowPhase.DELIVERY -> deliver(state)
        }

    private fun deliver(state: ChapterWorkflowState): DeliveryResult {
        val polished = state.completedOutput<PolishResult>(ChapterWorkflowPhase.POLISHING)?.content
        val draft = state.completedOutput<ChapterDraft>(ChapterWorkflowPhase.CONTENT_WRITING)?.content
        val content = polished?.takeIf { it.isNotBlank() } ?: draft?.takeIf { it.isNotBlank() }
            ?: throw WorkflowException(WorkflowError.VALIDATION_FAILED, "交付前没有正文")
        val chapter = chapterRef(state, NovelChapterStatus.COMPLETED)
        return sink.write(state.workId, chapter.id, chapter.title, content)
    }

    private suspend fun callJson(state: ChapterWorkflowState, phase: ChapterWorkflowPhase): JSONObject {
        val result = turns.run(state.workflowId, prompt(state, phase))
        if (result.status != TurnStatus.COMPLETED) {
            throw WorkflowException(
                WorkflowError.LLM_FAILED,
                "阶段 ${phase.key} 未完成: ${result.status.wire} ${result.error.orEmpty()}",
            )
        }
        val text = result.text.orEmpty()
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) {
            throw WorkflowException(WorkflowError.PARSE_FAILED, "阶段 ${phase.key} 未返回 JSON")
        }
        return runCatching { JSONObject(text.substring(start, end + 1)) }.getOrElse {
            throw WorkflowException(WorkflowError.PARSE_FAILED, "阶段 ${phase.key} JSON 解析失败: ${it.message}", it)
        }
    }

    /** Stable chapter identity across resumes; a new workflow uses workflowId. */
    fun chapterRef(state: ChapterWorkflowState, status: NovelChapterStatus): NovelChapter {
        val id = state.request.chapterId ?: "workflow-${state.workflowId}"
        val title = state.request.explicitOutline?.take(40)?.ifBlank { null }
            ?: state.request.requirement.take(40).ifBlank { "未命名章节" }
        return NovelChapter(
            id = id,
            volumeId = state.request.volumeId,
            title = title,
            order = 0,
            status = status,
            wordCount = 0,
            createdAt = state.createdAt,
            updatedAt = state.updatedAt,
        )
    }

    private fun prompt(state: ChapterWorkflowState, phase: ChapterWorkflowPhase): String {
        val prior = state.phaseRecords
            .filter { it.status == PhaseRecordStatus.COMPLETED && it.output != null }
            .joinToString("\n") { "${it.phase.key}: ${it.output!!.toJson()}" }
        val schema = when (phase) {
            ChapterWorkflowPhase.REQUIREMENT_ANALYSIS ->
                """{"chapter_goal":"…","core_events":["…"],"key_characters":["…"],"shuangdian":"…","constraints":[],"target_words":${state.request.targetWords}}"""
            ChapterWorkflowPhase.OUTLINE_GENERATION ->
                """{"scenes":[{"goal":"…","conflict":"…","hook":"…","summary":"…"}]}"""
            ChapterWorkflowPhase.CONTENT_WRITING -> """{"content":"完整正文"}"""
            ChapterWorkflowPhase.SELF_REVIEW -> """{"passed":true,"summary":"…","issues":[]}"""
            ChapterWorkflowPhase.POLISHING -> """{"content":"精修后正文","changes":["…"]}"""
            ChapterWorkflowPhase.MATERIAL_COLLECTION, ChapterWorkflowPhase.DELIVERY -> ""
        }
        return buildString {
            append("PHASE:").append(phase.key).append('\n')
            append("作品：").append(state.request.workTitle).append("（").append(state.request.genre).append("）\n")
            append("章节需求：").append(state.request.requirement).append('\n')
            append("目标字数：").append(state.request.targetWords).append('\n')
            if (prior.isNotBlank()) {
                append("已完成阶段产出：\n").append(SharedContextDigest.compress(prior)).append('\n')
            }
            append("只返回一个 JSON 对象，schema：").append(schema).append('\n')
            append("不要输出解释、Markdown 代码块或其它文本。")
        }
    }

    private suspend fun checkpoint(state: ChapterWorkflowState, phase: ChapterWorkflowPhase) {
        checkpoints.save(
            agentId = state.workflowId,
            taskId = taskKey(state),
            seq = phase.order,
            kind = CheckpointManager.KIND_PHASE,
            payload = state.toJson(),
            traceId = state.workflowId,
        )
    }

    private fun taskKey(state: ChapterWorkflowState): String =
        state.request.chapterId ?: "new"

    private fun List<WorkflowPhaseRecord>.replace(record: WorkflowPhaseRecord): List<WorkflowPhaseRecord> =
        map { if (it.phase == record.phase) record else it }
}
