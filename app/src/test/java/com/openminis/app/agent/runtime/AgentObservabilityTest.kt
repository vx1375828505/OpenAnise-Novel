package com.openminis.app.agent.runtime

import com.ai.assistance.quro.agent.runtime.AgentObservability
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AgentObservabilityTest {

    @Before
    fun setUp() = AgentObservability.reset()

    @After
    fun tearDown() = AgentObservability.reset()

    @Test
    fun `percentiles and failure rate use the recorded window`() {
        for (i in 1..100) AgentObservability.recordTurn(i.toLong(), ok = i % 10 != 0)
        val snap = AgentObservability.snapshot()
        assertEquals(100L, snap.turns)
        assertEquals(10L, snap.failedTurns)
        assertEquals(0.1, snap.failureRate, 1e-9)
        assertEquals(50, snap.turnLatencyP50Ms)
        assertEquals(95, snap.turnLatencyP95Ms)
    }

    @Test
    fun `token counters ignore empty updates`() {
        AgentObservability.recordTokens(0, 0)
        AgentObservability.recordTokens(12, 34)
        val snap = AgentObservability.snapshot()
        assertEquals(12L, snap.tokenInput)
        assertEquals(34L, snap.tokenOutput)
    }

    @Test
    fun `empty window reports zeros not NaN`() {
        val snap = AgentObservability.snapshot()
        assertEquals(0L, snap.turnLatencyP50Ms)
        assertEquals(0L, snap.turnLatencyP95Ms)
        assertTrue(snap.failureRate == 0.0)
    }
}
