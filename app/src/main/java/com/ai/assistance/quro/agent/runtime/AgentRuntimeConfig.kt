package com.ai.assistance.quro.agent.runtime

/**
 * S5 runtime knobs, all defaulting to the previous behaviour:
 *  - [maxDelegationDepth] 1 keeps “a sub agent cannot delegate” (depth 2 is the
 *    supported opt-in for a parent → child → grandchild chain);
 *  - [maxHops] bounds peer messaging across a delegation chain;
 *  - [maxMessagesPerTurn] bounds how many peer messages one correlation may send.
 */
object AgentRuntimeConfig {

    @Volatile
    var maxDelegationDepth: Int = 1
        set(value) { field = value.coerceIn(1, 4) }

    @Volatile
    var maxHops: Int = 2
        set(value) { field = value.coerceIn(1, 8) }

    @Volatile
    var maxMessagesPerTurn: Int = 8
        set(value) { field = value.coerceIn(1, 64) }

    fun canDelegateFrom(depth: Int): Boolean = depth < maxDelegationDepth

    fun snapshot(): org.json.JSONObject = org.json.JSONObject()
        .put("maxDelegationDepth", maxDelegationDepth)
        .put("maxHops", maxHops)
        .put("maxMessagesPerTurn", maxMessagesPerTurn)
}
