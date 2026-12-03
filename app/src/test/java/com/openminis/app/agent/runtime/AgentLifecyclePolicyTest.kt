package com.ai.assistance.quro.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S2: the supervisor's timing contract, driven by a fake clock.
 *
 * These assertions are the spec: three 30 s cycles before DEGRADED, then
 * 5 s / 30 s / 2 min / 10 min between restarts, five attempts, then FAILED.
 */
class AgentLifecyclePolicyTest {

    private val policy = AgentLifecyclePolicy()

    private fun resident(
        state: String = AgentState.RUNNING.wire,
        heartbeatAt: Long? = 0L,
        restartCount: Int = 0,
    ) = AgentRuntimeSnapshot(
        id = "a1",
        state = state,
        heartbeatAt = heartbeatAt,
        restartCount = restartCount,
        resident = true,
        homeSessionId = "s1",
    )

    @Test
    fun `processing home session refreshes the heartbeat`() {
        assertEquals(
            AgentDecision.Heartbeat(30_000L),
            policy.evaluate(resident(), now = 30_000L, homeSessionProcessing = true),
        )
    }

    @Test
    fun `degraded only after three stale cycles`() {
        // staleMs = 3 × 30 s = 90 s
        assertEquals(AgentDecision.None, policy.evaluate(resident(), 89_999L, false))
        assertEquals(
            AgentDecision.Degraded(90_000L),
            policy.evaluate(resident(), 90_000L, false),
        )
    }

    @Test
    fun `restart spacing is 5s 30s 2min 10min`() {
        val expected = listOf(5_000L, 30_000L, 120_000L, 600_000L)
        var origin = 0L
        for (attempt in 0 until expected.size) {
            val due = origin + policy.staleMs + expected[attempt]
            val degraded = resident(state = AgentState.DEGRADED.wire, heartbeatAt = origin, restartCount = attempt)
            assertEquals(
                "attempt $attempt must not fire early",
                AgentDecision.None,
                policy.evaluate(degraded, due - 1, false),
            )
            assertEquals(
                "attempt $attempt fires after ${expected[attempt]}ms",
                AgentDecision.Restart(attempt + 1, expected[attempt]),
                policy.evaluate(degraded, due, false),
            )
        }
    }

    @Test
    fun `sixth degradation with five restarts spent fails`() {
        val due = 0L + policy.staleMs + policy.backoffFor(5)
        val exhausted = resident(state = AgentState.DEGRADED.wire, restartCount = 5)
        assertEquals(AgentDecision.None, policy.evaluate(exhausted, due - 1, false))
        val failed = policy.evaluate(exhausted, due, false)
        assertTrue("expected FAILED, got $failed", failed is AgentDecision.Failed)
    }

    @Test
    fun `failed is terminal`() {
        assertEquals(
            AgentDecision.None,
            policy.evaluate(resident(state = AgentState.FAILED.wire), Long.MAX_VALUE / 2, false),
        )
    }

    @Test
    fun `non-resident idle for thirty minutes stops but resident does not`() {
        val idle = AgentRuntimeSnapshot(
            id = "b1",
            state = AgentState.IDLE.wire,
            heartbeatAt = 0L,
            restartCount = 0,
            resident = false,
            homeSessionId = "s2",
        )
        assertEquals(AgentDecision.None, policy.evaluate(idle, 29 * 60_000L, false))
        assertEquals(
            AgentDecision.StopIdle(30 * 60_000L),
            policy.evaluate(idle, 30 * 60_000L, false),
        )
        assertEquals(
            AgentDecision.None,
            policy.evaluate(idle.copy(resident = true), 30 * 60_000L, false),
        )
    }

    @Test
    fun `resident without a heartbeat is adopted instead of degraded`() {
        assertEquals(
            AgentDecision.Heartbeat(30_000L),
            policy.evaluate(resident(heartbeatAt = null), 30_000L, false),
        )
    }
}
