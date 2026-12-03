package com.ai.assistance.quro.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentSchedulerTest {

    private fun job(
        id: String,
        parent: String,
        agent: String? = null,
        priority: Int = 2,
        deadline: Long? = null,
    ) = ScheduledJob(id, parent, agent, priority, deadline)

    @Test
    fun `global cap six admits the sixth and queues the seventh`() {
        val five = (1..5).map { job("j$it", "p$it") }
        assertEquals(
            Admission.Start,
            AgentScheduler.admit(ScheduleRequest("sixth", "p-new"), five, now = 0),
        )
        val six = five + job("sixth", "p-new")
        assertEquals(
            Admission.Queue("global=6"),
            AgentScheduler.admit(ScheduleRequest("seventh", "p-other"), six, now = 0),
        )
    }

    @Test
    fun `per parent cap three`() {
        val running = (1..3).map { job("j$it", "p") }
        assertEquals(
            Admission.Queue("parent=3"),
            AgentScheduler.admit(ScheduleRequest("n", "p"), running, now = 0),
        )
        assertEquals(
            Admission.Start,
            AgentScheduler.admit(ScheduleRequest("n", "q"), running, now = 0),
        )
    }

    @Test
    fun `same named agent serializes across parents`() {
        val running = listOf(job("a", "p1", agent = "reviewer"))
        assertEquals(
            Admission.Queue("agent=reviewer"),
            AgentScheduler.admit(ScheduleRequest("b", "p2", agentKey = "reviewer"), running, now = 0),
        )
        assertEquals(
            Admission.Start,
            AgentScheduler.admit(ScheduleRequest("c", "p2", agentKey = "writer"), running, now = 0),
        )
    }

    @Test
    fun `expired deadline drops before quota`() {
        assertEquals(
            Admission.DropExpired,
            AgentScheduler.admit(
                ScheduleRequest("n", "p", deadlineAt = 1_000),
                (1..6).map { job("j$it", "p$it") },
                now = 1_000,
            ),
        )
    }

    @Test
    fun `priority ordering is P0 first then oldest`() {
        val ordered = AgentScheduler.orderQueue(
            listOf(
                job("low", "p", priority = 4),
                job("high", "p", priority = 0),
                job("mid", "p", priority = 2),
            ),
        ).map { it.jobId }
        assertEquals(listOf("high", "mid", "low"), ordered)
    }

    @Test
    fun `retry backoff doubles and caps`() {
        assertEquals(0L, AgentScheduler.retryDelayMs(0))
        assertEquals(1_000L, AgentScheduler.retryDelayMs(1))
        assertEquals(2_000L, AgentScheduler.retryDelayMs(2))
        assertEquals(4_000L, AgentScheduler.retryDelayMs(3))
        assertEquals(AgentScheduler.RETRY_MAX_MS, AgentScheduler.retryDelayMs(20))
        assertTrue(AgentScheduler.shouldRetry(attempt = 2, maxAttempts = 3))
        assertTrue(!AgentScheduler.shouldRetry(attempt = 3, maxAttempts = 3))
        assertTrue(!AgentScheduler.shouldRetry(attempt = 1, maxAttempts = null))
    }
}
