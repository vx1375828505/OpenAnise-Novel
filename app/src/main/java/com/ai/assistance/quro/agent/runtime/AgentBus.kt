package com.ai.assistance.quro.agent.runtime

import com.ai.assistance.quro.agent.jobs.AgentCallback
import com.ai.assistance.quro.agent.jobs.AgentJobRegistry
import com.ai.assistance.quro.logging.AppLogger
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * One durable bus envelope.
 *
 * `correlationId` is the thread that ties a parent task, every child it spawns,
 * and the child's result back to that parent: it is assigned when the parent
 * session first delegates, inherited by nested delegations through the child
 * session id, and copied onto every emitted bus row.
 */
data class BusEnvelope(
    val msgId: String,
    val correlationId: String,
    val fromAgent: String,
    val toAgent: String,
    val taskId: String?,
    val kind: String,
    val payloadJson: String,
    val createdAt: Long = System.currentTimeMillis(),
    /** S5: bus → turn → checkpoint correlation, defaults to [correlationId]. */
    val traceId: String = correlationId,
)

/**
 * S1 durable agent bus: the transport behind parent → child steering and
 * child → parent result delivery.
 *
 * ## Semantics
 *
 * - **At-least-once**: an envelope is persisted as `pending` before the first
 *   delivery attempt. A crash between attempts leaves it recoverable via
 *   [resumePending]; retries stop only on acceptance or [MAX_ATTEMPTS].
 * - **Idempotent consumers**: every successful delivery also writes
 *   (`msg_id`, consumer) into `agent_bus_inbox`. A redelivered envelope whose
 *   ledger row already exists is marked delivered without running the side
 *   effect again.
 * - **Dead letters**: past [MAX_ATTEMPTS] the row becomes `dead` with the last
 *   error, queryable through [deadLetters].
 *
 * ## Threading
 *
 * [publishChildResult] is called from the main thread inside
 * `AgentJobRegistry.finish`; it returns immediately and hands the row to one
 * dedicated thread, so all bus rows are written and retried in order. Parent →
 * child steering still answers synchronously ([publishParentMessage] returns
 * the first attempt's result) because the `steer` tool contract is
 * "was this delivered now?"; a failed attempt is then retried off-thread.
 *
 * With no DAO installed (unit tests, or before app startup finishes) the bus
 * falls back to the direct dispatcher so behaviour is unchanged.
 */
object AgentBus {

    private const val TAG = "AgentBus"

    const val KIND_CHILD_RESULT = "child_result"
    const val KIND_PARENT_MESSAGE = "parent_message"
    const val KIND_PEER_MESSAGE = "peer_message"

    const val STATE_PENDING = "pending"
    const val STATE_DELIVERED = "delivered"
    const val STATE_DEAD = "dead"

    const val MAX_ATTEMPTS = 5

    @Volatile
    private var dao: AgentRuntimeDao? = null

    private val dispatcher = Executors
        .newSingleThreadExecutor { runnable -> Thread(runnable, "agent-bus") }
        .asCoroutineDispatcher()

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    /** Installed by MinisApp after the v15 → v16 migration has completed. */
    fun install(dao: AgentRuntimeDao) {
        this.dao = dao
    }

    val isInstalled: Boolean get() = dao != null

    /**
     * Child → parent completion. Returns false when the bus is not installed;
     * the caller then keeps its legacy direct-dispatch path (unit tests).
     */
    fun publishChildResult(
        parentSessionId: String,
        jobId: String,
        correlationId: String,
        callback: AgentCallback,
    ): Boolean {
        val target = dao ?: return false
        val envelope = BusEnvelope(
            msgId = UUID.randomUUID().toString(),
            correlationId = correlationId,
            fromAgent = callback.childSessionId ?: jobId,
            toAgent = parentSessionId,
            taskId = jobId,
            kind = KIND_CHILD_RESULT,
            payloadJson = childResultPayload(callback),
        )
        scope.launch {
            runCatching {
                target.upsertBusOutbox(envelope.toRow(STATE_PENDING, 0, null, envelope.createdAt, null))
                deliverWithRetry(target, envelope)
            }.onFailure { AppLogger.warning(TAG, "child result ${jobId.take(8)} not persisted: ${it.message}") }
        }
        return true
    }

    /**
     * Parent → child steering.
     *
     * With the bus installed the message is persisted BEFORE the caller gets an
     * answer: `true` means "accepted by the durable bus", not "the child already
     * saw it". Delivery then runs on the bus thread, retries on failure, and
     * dead-letters after [MAX_ATTEMPTS] — the `steer` tool can no longer lose a
     * message to a process kill between the call and the child's turn.
     * Without a DAO (unit tests) the direct hook is used as before.
     */
    fun publishParentMessage(
        fromSessionId: String,
        toSessionId: String,
        jobId: String,
        correlationId: String,
        text: String,
        deliver: () -> Boolean,
    ): Boolean {
        val target = dao ?: return deliver()
        val envelope = BusEnvelope(
            msgId = UUID.randomUUID().toString(),
            correlationId = correlationId,
            fromAgent = fromSessionId,
            toAgent = toSessionId,
            taskId = jobId,
            kind = KIND_PARENT_MESSAGE,
            payloadJson = JSONObject().put("text", text).toString(),
        )
        scope.launch {
            runCatching {
                target.upsertBusOutbox(envelope.toRow(STATE_PENDING, 0, null, envelope.createdAt, null))
                deliverWithRetry(target, envelope)
            }.onFailure { AppLogger.warning(TAG, "parent message ${jobId.take(8)} not persisted: ${it.message}") }
        }
        return true
    }

    /**
     * S5 peer message on a work topic. Persisted before returning, delivered
     * asynchronously with the same at-least-once / dedup semantics as the other
     * two kinds. Null means the bus is not installed.
     */
    fun publishPeerMessage(
        fromAgent: String,
        toAgent: String,
        toSessionId: String,
        correlationId: String,
        traceId: String,
        topic: String,
        text: String,
        hop: Int,
    ): String? {
        val target = dao ?: return null
        val envelope = BusEnvelope(
            msgId = UUID.randomUUID().toString(),
            correlationId = correlationId,
            fromAgent = fromAgent,
            toAgent = toAgent,
            taskId = null,
            kind = KIND_PEER_MESSAGE,
            payloadJson = JSONObject()
                .put("text", text)
                .put("topic", topic)
                .put("hop", hop)
                .put("to_session", toSessionId)
                .toString(),
            traceId = traceId,
        )
        scope.launch {
            runCatching {
                target.upsertBusOutbox(envelope.toRow(STATE_PENDING, 0, null, envelope.createdAt, null))
                deliverWithRetry(target, envelope)
            }.onFailure { AppLogger.warning(TAG, "peer message ${envelope.msgId.take(8)} not persisted: ${it.message}") }
        }
        return envelope.msgId
    }

    /** Retry every row a previous process left pending. */
    fun resumePending() {
        val target = dao ?: return
        scope.launch {
            val rows = runCatching { target.pendingBusOutbox() }.getOrElse {
                AppLogger.warning(TAG, "pending scan failed: ${it.message}")
                return@launch
            }
            for (row in rows) {
                deliverWithRetry(target, row.toEnvelope(), startAttempts = row.attempts)
            }
        }
    }

    suspend fun deadLetters(limit: Int = 100): List<AgentBusOutboxEntity> =
        dao?.deadLetterBus(limit).orEmpty()

    // ── delivery ────────────────────────────────────────────────────────

    private suspend fun deliverWithRetry(
        target: AgentRuntimeDao,
        envelope: BusEnvelope,
        startAttempts: Int = 0,
    ) {
        var attempts = startAttempts
        if (attempts >= MAX_ATTEMPTS) {
            target.updateBusState(
                envelope.msgId, STATE_DEAD, attempts, "retry budget exhausted on restart",
                System.currentTimeMillis(), null,
            )
            return
        }
        while (attempts < MAX_ATTEMPTS) {
            val ok = runCatching { deliver(envelope) }.getOrElse { e ->
                AppLogger.warning(TAG, "deliver ${envelope.msgId.take(8)} threw: ${e.message}")
                false
            }
            attempts++
            val now = System.currentTimeMillis()
            if (ok) {
                target.updateBusState(envelope.msgId, STATE_DELIVERED, attempts, null, now, now)
                AppLogger.info(TAG, "DELIVERED ${envelope.kind} ${envelope.msgId.take(8)} -> ${envelope.toAgent.take(8)} attempt=$attempts")
                return
            }
            if (attempts >= MAX_ATTEMPTS) {
                target.updateBusState(
                    envelope.msgId, STATE_DEAD, attempts, "delivery failed after $attempts attempts", now, null,
                )
                AppLogger.warning(TAG, "DEAD ${envelope.kind} ${envelope.msgId.take(8)} -> ${envelope.toAgent.take(8)}")
                return
            }
            target.updateBusState(envelope.msgId, STATE_PENDING, attempts, "attempt $attempts failed", now, null)
            delay(250L * attempts)
        }
    }

    /**
     * Runs the consumer side effect once per (envelope, consumer).
     *
     * The ledger row is written AFTER the side effect succeeds: if the process
     * dies between the two, the retry runs the effect again rather than
     * dropping it — at-least-once is the contract, and consumers are expected
     * to be idempotent. Once the row exists, every later retry is a pure ACK.
     */
    private suspend fun deliver(envelope: BusEnvelope): Boolean {
        val target = dao ?: return false
        val consumer = consumerOf(envelope)
        if (target.busInboxCount(envelope.msgId, consumer) > 0) return true
        val ok = when (envelope.kind) {
            KIND_CHILD_RESULT -> {
                val dispatcher = AgentJobRegistry.followUpDispatcher
                val xml = renderChildResult(envelope.payloadJson)
                if (dispatcher == null || xml == null) {
                    false
                } else {
                    dispatcher(envelope.toAgent, xml, envelope.taskId ?: envelope.msgId)
                    true
                }
            }
            KIND_PARENT_MESSAGE -> {
                val text = JSONObject(envelope.payloadJson).optString("text", "")
                if (text.isEmpty()) {
                    false
                } else {
                    AgentJobRegistry.deliverSteerToChild(envelope.taskId ?: "", text)
                }
            }
            KIND_PEER_MESSAGE -> {
                val o = JSONObject(envelope.payloadJson)
                val text = o.optString("text", "")
                val toSession = o.optString("to_session", envelope.toAgent)
                val dispatcher = AgentJobRegistry.followUpDispatcher
                if (text.isEmpty() || toSession.isEmpty() || dispatcher == null) {
                    false
                } else {
                    val prefix = "[Peer message · ${o.optString("topic", "")}]"
                    dispatcher(toSession, "$prefix\n$text", envelope.msgId)
                    true
                }
            }
            else -> false
        }
        if (ok) {
            target.claimBusInbox(
                AgentBusInboxEntity(envelope.msgId, consumer, System.currentTimeMillis()),
            )
        }
        return ok
    }

    private fun consumerOf(envelope: BusEnvelope): String =
        when (envelope.kind) {
            KIND_CHILD_RESULT -> "parent:${envelope.toAgent}"
            KIND_PEER_MESSAGE -> "peer:${envelope.toAgent}"
            else -> "child:${envelope.toAgent}"
        }

    // ── payload / rendering ─────────────────────────────────────────────

    /** `<agent_callback>` is one RENDERING of a child-result bus event. */
    fun renderChildResult(payloadJson: String): String? {
        val o = runCatching { JSONObject(payloadJson) }.getOrNull() ?: return null
        fun opt(key: String): String? =
            if (o.has(key) && !o.isNull(key)) o.opt(key)?.toString() else null
        val kind = when (opt("kind")) {
            AgentCallback.Kind.PROGRESS.wire -> AgentCallback.Kind.PROGRESS
            AgentCallback.Kind.FINISHED.wire -> AgentCallback.Kind.FINISHED
            else -> return null
        }
        val jobId = opt("jobId") ?: return null
        return runCatching {
            AgentCallback(
                kind = kind,
                jobId = jobId,
                childSessionId = opt("childSessionId"),
                title = opt("title") ?: "",
                status = opt("status") ?: "done",
                tier = opt("tier"),
                elapsed = opt("elapsed"),
                tool = opt("tool"),
                activity = opt("activity"),
                turn = opt("turn")?.toIntOrNull(),
                agentName = opt("agentName"),
                summary = opt("summary"),
                siblings = opt("siblings"),
                body = opt("body") ?: "",
            ).xml
        }.getOrNull()
    }

    internal fun childResultPayload(cb: AgentCallback): String = JSONObject()
        .put("kind", cb.kind.wire)
        .put("jobId", cb.jobId)
        .put("childSessionId", cb.childSessionId)
        .put("title", cb.title)
        .put("status", cb.status)
        .put("tier", cb.tier)
        .put("elapsed", cb.elapsed)
        .put("tool", cb.tool)
        .put("activity", cb.activity)
        .put("turn", cb.turn)
        .put("agentName", cb.agentName)
        .put("summary", cb.summary)
        .put("siblings", cb.siblings)
        .put("body", cb.body)
        .toString()

    private fun BusEnvelope.toRow(
        state: String,
        attempts: Int,
        lastError: String?,
        updatedAt: Long,
        deliveredAt: Long?,
    ): AgentBusOutboxEntity = AgentBusOutboxEntity(
        msgId = msgId,
        correlationId = correlationId,
        fromAgent = fromAgent,
        toAgent = toAgent,
        taskId = taskId,
        kind = kind,
        payloadJson = payloadJson,
        state = state,
        attempts = attempts,
        maxAttempts = MAX_ATTEMPTS,
        lastError = lastError,
        createdAt = createdAt,
        updatedAt = updatedAt,
        deliveredAt = deliveredAt,
        traceId = traceId,
    )

    private fun AgentBusOutboxEntity.toEnvelope(): BusEnvelope = BusEnvelope(
        msgId = msgId,
        correlationId = correlationId,
        fromAgent = fromAgent,
        toAgent = toAgent,
        taskId = taskId,
        kind = kind,
        payloadJson = payloadJson,
        createdAt = createdAt,
        traceId = traceId ?: correlationId,
    )
}
