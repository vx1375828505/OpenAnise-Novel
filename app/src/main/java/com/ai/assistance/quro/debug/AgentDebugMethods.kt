package com.ai.assistance.quro.debug

import android.content.Context
import com.ai.assistance.quro.agent.jobs.AgentJobRegistry
import com.ai.assistance.quro.agent.runtime.AgentObservability
import com.ai.assistance.quro.agent.runtime.AgentP2P
import com.ai.assistance.quro.agent.runtime.AgentRuntimeConfig
import com.ai.assistance.quro.service.SessionConcurrencyManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * S5 operator surface: queue depth, busy ratio, turn latency percentiles,
 * failure rate, dead letters, token counters, recent events, and the P2P
 * policy drivers (bind / send / config). Everything the UI panel will later
 * call is reachable here without touching the screen first.
 */
internal object AgentDebugMethods {

    val names: Set<String> = setOf(
        "debug.agent.stats",
        "debug.agent.events",
        "debug.agent.bindTopic",
        "debug.agent.send",
        "debug.agent.config",
    )

    val specs: List<DebugMethodRegistry.MethodSpec> by lazy {
        listOf(
            spec(
                "debug.agent.stats",
                "Agent runtime observability snapshot: queue depth, running jobs, busy ratio, turn latency P50/P95, failure rate, dead letters, token counters.",
                emptyList(),
                "{queueDepth, runningJobs, busyRatio, turnLatencyP50Ms, turnLatencyP95Ms, turns, failedTurns, failureRate, deadLetterCount, tokens:{input,output}}",
                JSONObject(),
            ),
            spec(
                "debug.agent.events",
                "Recent agent_events rows, newest first. Optional correlationId filters one trace.",
                listOf(
                    DebugMethodRegistry.ParamSpec("limit", "int", false, 50, "1..500"),
                    DebugMethodRegistry.ParamSpec("correlationId", "string", false, null, "Filter one trace"),
                ),
                "{events:[{id,taskId,correlationId,type,createdAt,payload}]}",
                JSONObject().put("limit", 50),
            ),
            spec(
                "debug.agent.bindTopic",
                "Bind a session to a work topic (novel/{workId}) with capabilities and hop depth. Required before agent_send.",
                listOf(
                    DebugMethodRegistry.ParamSpec("sessionId", "string", true, null, "Session id"),
                    DebugMethodRegistry.ParamSpec("agentId", "string", true, null, "Agent id"),
                    DebugMethodRegistry.ParamSpec("workId", "string", true, null, "Novel work id"),
                    DebugMethodRegistry.ParamSpec("capabilities", "[string]", false, null, "e.g. [outline, prose]"),
                    DebugMethodRegistry.ParamSpec("hop", "int", false, 0, "Delegation depth"),
                ),
                "{agentId, sessionId, topic, capabilities, hop}",
                JSONObject().put("sessionId", "…").put("agentId", "reviewer").put("workId", "w1"),
            ),
            spec(
                "debug.agent.send",
                "Send a peer message through the durable bus. Rejected when the target is outside the sender's topic, lacks the capability, exceeds hops, or hits the per-turn budget.",
                listOf(
                    DebugMethodRegistry.ParamSpec("sessionId", "string", true, null, "Bound sender session"),
                    DebugMethodRegistry.ParamSpec("toAgent", "string", true, null, "Target agent id"),
                    DebugMethodRegistry.ParamSpec("message", "string", true, null, "Body"),
                    DebugMethodRegistry.ParamSpec("capability", "string", false, null, "Required target capability"),
                    DebugMethodRegistry.ParamSpec("correlationId", "string", false, null, "Trace / thread id"),
                ),
                "{ok, msg_id?, trace_id?, topic?, reason?}",
                JSONObject().put("sessionId", "…").put("toAgent", "reviewer").put("message", "check ch3"),
            ),
            spec(
                "debug.agent.config",
                "Read or update S5 runtime limits (maxDelegationDepth, maxHops, maxMessagesPerTurn). Omitted fields are unchanged.",
                listOf(
                    DebugMethodRegistry.ParamSpec("maxDelegationDepth", "int", false, null, "1..4"),
                    DebugMethodRegistry.ParamSpec("maxHops", "int", false, null, "1..8"),
                    DebugMethodRegistry.ParamSpec("maxMessagesPerTurn", "int", false, null, "1..64"),
                ),
                "{maxDelegationDepth, maxHops, maxMessagesPerTurn}",
                JSONObject().put("maxDelegationDepth", 2),
            ),
        )
    }

    suspend fun dispatch(context: Context, method: String, params: JSONObject): Any = when (method) {
        "debug.agent.stats" -> stats()
        "debug.agent.events" -> events(params)
        "debug.agent.bindTopic" -> bind(params)
        "debug.agent.send" -> send(params)
        "debug.agent.config" -> config(params)
        else -> throw RPCException(-32601, "Method not found: $method")
    }

    private suspend fun stats(): JSONObject {
        val snap = AgentObservability.snapshot()
        val running = AgentJobRegistry.totalRunningChildJobCount
        val queued = AgentJobRegistry.totalQueuedDelegations
        val slots = SessionConcurrencyManager.maxConcurrent.coerceAtLeast(1)
        return JSONObject()
            .put("queueDepth", queued)
            .put("runningJobs", running)
            .put("busyRatio", (running.toDouble() / slots).coerceIn(0.0, 1.0))
            .put("turnLatencyP50Ms", snap.turnLatencyP50Ms)
            .put("turnLatencyP95Ms", snap.turnLatencyP95Ms)
            .put("turns", snap.turns)
            .put("failedTurns", snap.failedTurns)
            .put("failureRate", snap.failureRate)
            .put("deadLetterCount", AgentObservability.deadLetterCount())
            .put(
                "tokens",
                JSONObject().put("input", snap.tokenInput).put("output", snap.tokenOutput),
            )
            .put("config", AgentRuntimeConfig.snapshot())
    }

    private suspend fun events(params: JSONObject): JSONObject {
        val limit = params.optInt("limit", 50)
        val correlation = params.optString("correlationId", "").ifBlank { null }
        val arr = JSONArray()
        for (e in AgentObservability.recentEvents(limit)) {
            if (correlation != null && e.correlationId != correlation) continue
            arr.put(
                JSONObject()
                    .put("id", e.id)
                    .put("taskId", e.taskId)
                    .put("correlationId", e.correlationId)
                    .put("type", e.type)
                    .put("createdAt", e.createdAt)
                    .put("payload", e.payloadJson),
            )
        }
        return JSONObject().put("events", arr)
    }

    private fun bind(params: JSONObject): JSONObject {
        val caps = params.optJSONArray("capabilities")?.let { a ->
            (0 until a.length()).mapNotNull { a.optString(it).takeIf(String::isNotBlank) }.toSet()
        } ?: emptySet()
        val peer = AgentP2P.bind(
            sessionId = params.optString("sessionId").ifBlank { throw RPCException(-32602, "sessionId is required") },
            agentId = params.optString("agentId").ifBlank { throw RPCException(-32602, "agentId is required") },
            workId = params.optString("workId").ifBlank { throw RPCException(-32602, "workId is required") },
            capabilities = caps,
            hop = params.optInt("hop", 0),
        )
        return JSONObject()
            .put("agentId", peer.agentId)
            .put("sessionId", peer.sessionId)
            .put("topic", peer.topic)
            .put("capabilities", JSONArray(peer.capabilities.toList()))
            .put("hop", peer.hop)
    }

    private fun send(params: JSONObject): JSONObject = AgentP2P.send(
        senderSessionId = params.optString("sessionId").ifBlank { throw RPCException(-32602, "sessionId is required") },
        toAgentId = params.optString("toAgent").ifBlank { throw RPCException(-32602, "toAgent is required") },
        message = params.optString("message", ""),
        capability = params.optString("capability", "").ifBlank { null },
        correlationId = params.optString("correlationId", "").ifBlank { null },
    )

    private fun config(params: JSONObject): JSONObject {
        if (params.has("maxDelegationDepth")) AgentRuntimeConfig.maxDelegationDepth = params.optInt("maxDelegationDepth")
        if (params.has("maxHops")) AgentRuntimeConfig.maxHops = params.optInt("maxHops")
        if (params.has("maxMessagesPerTurn")) AgentRuntimeConfig.maxMessagesPerTurn = params.optInt("maxMessagesPerTurn")
        return AgentRuntimeConfig.snapshot()
    }

    private fun spec(
        name: String,
        description: String,
        params: List<DebugMethodRegistry.ParamSpec>,
        returns: String,
        example: JSONObject,
    ) = DebugMethodRegistry.MethodSpec(name, description, params, returns, example)
}
