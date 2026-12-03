package com.ai.assistance.quro.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentArbiterTest {

    private fun finding(
        key: String,
        statement: String,
        authority: Authority = Authority.P2_MATERIAL,
        severity: FindingSeverity = FindingSeverity.WARN,
        evidence: List<String> = listOf("evidence"),
        confidence: Double = 0.5,
        locator: String = "",
    ) = Finding(key, statement, authority, severity, evidence, confidence, locator)

    @Test
    fun `same key dedupes keeping higher severity and unioned evidence`() {
        val merged = AgentArbiter.dedupe(
            listOf(
                finding("k", "warn", severity = FindingSeverity.WARN, evidence = listOf("a")),
                finding("k", "block", severity = FindingSeverity.BLOCKING, evidence = listOf("b")),
            ),
        ).single()
        assertEquals(FindingSeverity.BLOCKING, merged.severity)
        assertEquals(listOf("a", "b"), merged.evidence)
    }

    @Test
    fun `higher authority wins`() {
        val result = AgentArbiter.arbitrate(
            listOf(
                finding("k", "outline says", authority = Authority.P4_OUTLINE),
                finding("k", "final text says", authority = Authority.P1_FINAL_TEXT),
            ),
        )
        assertEquals("final text says", result.accepted.single().statement)
        assertTrue(result.pendingUser.isEmpty())
    }

    @Test
    fun `user instruction overrides everything`() {
        val result = AgentArbiter.arbitrate(
            listOf(
                finding("k", "material", authority = Authority.P2_MATERIAL),
                finding("k", "user", authority = Authority.P0_USER),
            ),
        )
        assertEquals(Authority.P0_USER, result.accepted.single().authority)
    }

    @Test
    fun `same authority and severity escalates with both evidence sets`() {
        val result = AgentArbiter.arbitrate(
            listOf(
                finding("k", "A", evidence = listOf("ch1")),
                finding("k", "B", evidence = listOf("ch2")),
            ),
        )
        assertTrue(result.accepted.isEmpty())
        val decision = result.pendingUser.single()
        assertEquals(listOf("ch1"), decision.evidenceA)
        assertEquals(listOf("ch2"), decision.evidenceB)
        assertTrue(decision.authorityClause.contains("升级用户"))
    }

    @Test
    fun `three non-converged rounds escalate blocking work`() {
        val round1 = listOf(finding("k", "short", severity = FindingSeverity.BLOCKING, evidence = listOf("e1")))
        val round2 = listOf(finding("k", "a much longer statement", severity = FindingSeverity.BLOCKING, evidence = listOf("e2")))
        val round3 = listOf(finding("k", "an even much longer statement again", severity = FindingSeverity.BLOCKING, evidence = listOf("e3")))
        val result = AgentArbiter.evaluateRounds(listOf(round1, round2, round3))
        assertTrue("expected escalation, got $result", result.pendingUser.isNotEmpty())
        assertTrue(result.pendingUser.any { it.authorityClause.contains("3 轮") || it.authorityClause.contains("§5") })
    }

    @Test
    fun `length delta under five percent counts as converged`() {
        val a = listOf(finding("k", "x".repeat(1000)))
        val b = listOf(finding("k", "x".repeat(1010)))
        assertTrue(AgentArbiter.converged(a, b))
        assertTrue(!AgentArbiter.converged(a, listOf(finding("k", "x".repeat(1200)))))
    }
}
