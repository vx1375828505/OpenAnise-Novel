package com.ai.assistance.quro.agent.runtime

import com.ai.assistance.quro.agent.Level
import com.ai.assistance.quro.agent.ToolLoopDetector
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/** One agent's address on a work topic. [hop] is its delegation depth. */
data class AgentPeer(
    val agentId: String,
    val sessionId: String,
    val workId: String,
    val capabilities: Set<String> = emptySet(),
    val hop: Int = 0,
) {
    val topic: String get() = AgentP2P.topic(workId)
}

/**
 * S5 peer messaging.
 *
 * Every work is one topic (`novel/{workId}`). A sub agent may send ONLY to an
 * agent bound to the SAME topic; there is no way to name an arbitrary agent
 * outside it. Subscriptions are capability sets: a caller that asks for a
 * capability the target did not register is rejected.
 *
 * Loop safety reuses [ToolLoopDetector] and adds two explicit ceilings:
 * delegation hops ([AgentRuntimeConfig.maxHops]) and messages per correlation
 * ([AgentRuntimeConfig.maxMessagesPerTurn]). A blocked send is logged as an
 * `agent.send_blocked` event.
 *
 * Binding is an explicit integration point (`debug.agent.bindTopic` until the
 * merged UI panel lands); an unbound session is rejected with `not_bound`
 * rather than being allowed to claim a topic from tool arguments.
 */
object AgentP2P {

    private const val TAG = "AgentP2P"
    const val TOOL_NAME = "agent_send"

    private val bySession = ConcurrentHashMap<String, AgentPeer>()
    private val byAgent = ConcurrentHashMap<String, AgentPeer>()
    private val guard = SendGuard()

    fun topic(workId: String): String = "novel/$workId"

    @Synchronized
    fun bind(
        sessionId: String,
        agentId: String,
        workId: String,
        capabilities: Set<String> = emptySet(),
        hop: Int = 0,
    ): AgentPeer {
        require(sessionId.isNotBlank() && agentId.isNotBlank() && workId.isNotBlank()) {
            "sessionId/agentId/workId must not be blank"
        }
        bySession[sessionId]?.let { byAgent.remove(it.agentId) }
        val peer = AgentPeer(agentId, sessionId, workId, capabilities, hop.coerceAtLeast(0))
        bySession[sessionId] = peer
        byAgent[agentId] = peer
        return peer
    }

    @Synchronized
    fun unbind(sessionId: String) {
        bySession.remove(sessionId)?.let { byAgent.remove(it.agentId) }
    }

    fun peer(sessionId: String): AgentPeer? = bySession[sessionId]

    fun peerByAgent(agentId: String): AgentPeer? = byAgent[agentId]

    /** Test isolation: drop bindings and the guard's per-turn counter. */
    internal fun resetForTest() {
        bySession.clear()
        byAgent.clear()
        guard.reset()
    }

    /** Pure rule evaluation; null = allowed. */
    internal fun rejectionReason(sender: AgentPeer, target: AgentPeer?, capability: String?): String? {
        if (sender.workId.isBlank()) return "not_bound"
        if (target == null) return "unknown_target"
        if (target.workId != sender.workId) return "cross_topic"
        if (capability != null && capability.isNotBlank() && capability !in target.capabilities) {
            return "capability_mismatch"
        }
        if (sender.hop + 1 > AgentRuntimeConfig.maxHops) return "hop_limit"
        return null
    }

    /**
     * Tool entry point. [turnKey] scopes the per-turn message budget; the tool
     * uses the correlation id (or the sender session when absent).
     */
    fun send(
        senderSessionId: String,
        toAgentId: String,
        message: String,
        capability: String? = null,
        correlationId: String? = null,
        turnKey: String = correlationId ?: senderSessionId,
    ): JSONObject {
        val sender = peer(senderSessionId)
            ?: return blocked("not_bound", null, "session 未绑定作品 topic", senderSessionId)
        val receiver = peerByAgent(toAgentId)
            ?: return blocked("unknown_target", null, "目标 agent 未绑定", senderSessionId)
        val reason = rejectionReason(sender, receiver, capability)
        if (reason != null) {
            return blocked(reason, receiver, "拒绝 $toAgentId", senderSessionId)
        }
        if (message.isBlank()) {
            return blocked("empty_message", receiver, "消息为空", senderSessionId)
        }
        guard.allow(turnKey, toAgentId, correlationId)?.let {
            return blocked(it, receiver, "单回合消息数或循环上限", senderSessionId)
        }
        val traceId = correlationId ?: sender.sessionId
        val msgId = AgentBus.publishPeerMessage(
            fromAgent = sender.agentId,
            toAgent = receiver.agentId,
            toSessionId = receiver.sessionId,
            correlationId = traceId,
            traceId = traceId,
            topic = sender.topic,
            text = message,
            hop = sender.hop + 1,
        )
        if (msgId == null) {
            guard.rollback(turnKey)
            return blocked("bus_unavailable", receiver, "总线未安装，消息未发送", senderSessionId)
        }
        guard.commit(turnKey, toAgentId, "queued:$msgId")
        return JSONObject()
            .put("ok", true)
            .put("msg_id", msgId)
            .put("trace_id", traceId)
            .put("topic", sender.topic)
            .put("to_agent", receiver.agentId)
            .put("hop", sender.hop + 1)
    }

    private fun blocked(reason: String, target: AgentPeer?, detail: String, sessionId: String): JSONObject {
        AgentObservability.event(
            type = "agent.send_blocked",
            traceId = sessionId,
            payload = JSONObject().put("reason", reason).put("detail", detail)
                .put("to_agent", target?.agentId),
        )
        return JSONObject().put("ok", false).put("reason", reason).put("detail", detail)
    }

    /**
     * Reuses [ToolLoopDetector] for repeated identical peer sends, plus the hop
     * and per-turn budget. One instance: peer sends are low-volume, and a stuck
     * agent must trip the detector across turns, not per call.
     */
    private class SendGuard {
        private val detector = ToolLoopDetector()
        private var key: String? = null
        private var count = 0

        @Synchronized
        fun allow(turnKey: String, toAgent: String, correlationId: String?): String? {
            if (key != turnKey) {
                key = turnKey
                count = 0
                detector.reset()
            }
            if (count >= AgentRuntimeConfig.maxMessagesPerTurn) return "turn_limit"
            val check = detector.check(TOOL_NAME, mapOf("to" to toAgent, "trace" to correlationId))
            if (check.level == Level.CRITICAL) return "loop_blocked"
            count += 1
            return null
        }

        @Synchronized
        fun rollback(turnKey: String) {
            if (key == turnKey) count = (count - 1).coerceAtLeast(0)
        }

        @Synchronized
        fun commit(turnKey: String, toAgent: String, result: String) {
            if (key == turnKey) detector.record(TOOL_NAME, mapOf("to" to toAgent), result)
        }

        @Synchronized
        fun reset() {
            key = null
            count = 0
            detector.reset()
        }
    }
}
