package com.ai.assistance.quro.tools

import com.ai.assistance.quro.agent.runtime.AgentP2P
import com.ai.assistance.quro.data.model.AgentToolDefinition
import com.ai.assistance.quro.data.model.AgentToolParam
import org.json.JSONObject

/**
 * S5 `agent_send`: a sub agent may message a peer on the SAME work topic
 * (`novel/{workId}`). The sender's topic is resolved from its session binding,
 * never from tool arguments, so a child cannot address an agent outside its
 * work. Capability + hop + per-turn limits are enforced by [AgentP2P].
 */
object AgentSendTool {

    const val NAME = AgentP2P.TOOL_NAME

    fun definition(): AgentToolDefinition = AgentToolDefinition(
        name = NAME,
        description = "Send a short message to a peer agent working on the same novel. " +
            "Only agents subscribed to the same work topic are reachable; you cannot choose " +
            "an arbitrary agent. Use it to hand over a finding or ask a peer for one piece " +
            "of information, not to re-delegate your whole task. Delivery is asynchronous " +
            "and at-least-once; the recipient de-duplicates by message id.",
        parameters = mapOf(
            "tool_title" to AgentToolParam("string", "A concise 5-10 word summary shown to the user."),
            "to_agent" to AgentToolParam("string", "The peer agent id exactly as listed in your context."),
            "message" to AgentToolParam("string", "The message body. Keep it self-contained."),
            "capability" to AgentToolParam("string", "Optional capability the recipient must have subscribed to (e.g. outline, prose, review)."),
            "correlation_id" to AgentToolParam("string", "Optional trace/correlation id to keep the exchange in one thread."),
        ),
        required = listOf("tool_title", "to_agent", "message"),
        propertyOrdering = listOf("tool_title", "to_agent", "message", "capability", "correlation_id"),
    )

    /** Returns the JSON contract string; never throws. */
    fun execute(argsJson: String, senderSessionId: String): String {
        val o = runCatching { JSONObject(argsJson) }.getOrElse { JSONObject() }
        val to = o.optString("to_agent", "").trim()
        if (to.isEmpty()) {
            return JSONObject().put("ok", false).put("reason", "missing_to_agent").toString()
        }
        return AgentP2P.send(
            senderSessionId = senderSessionId,
            toAgentId = to,
            message = o.optString("message", ""),
            capability = o.optString("capability", "").takeIf { it.isNotBlank() },
            correlationId = o.optString("correlation_id", "").takeIf { it.isNotBlank() },
        ).toString()
    }
}
