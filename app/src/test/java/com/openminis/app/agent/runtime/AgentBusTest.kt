package com.ai.assistance.quro.agent.runtime

import com.ai.assistance.quro.agent.jobs.AgentCallback
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * S1: `<agent_callback>` is one rendering of a child-result bus event. The
 * payload must round-trip losslessly, otherwise a result that survived a
 * process restart would reach the parent with fields dropped.
 */
class AgentBusTest {

    @Test
    fun `finished child result renders the identical agent_callback`() {
        val cb = AgentCallback(
            kind = AgentCallback.Kind.FINISHED,
            jobId = "job-1",
            childSessionId = "child-1",
            title = "Fix the parser",
            status = "done",
            tier = "primary",
            elapsed = "1m02s",
            agentName = "helper",
            summary = "tools bash×2 · turns 3",
            siblings = "other = running",
            body = "line one\n<b>quoted & escaped</b>",
        )
        assertEquals(cb.xml, AgentBus.renderChildResult(AgentBus.childResultPayload(cb)))
    }

    @Test
    fun `progress child result keeps turn and last message`() {
        val cb = AgentCallback(
            kind = AgentCallback.Kind.PROGRESS,
            jobId = "job-2",
            childSessionId = "child-2",
            title = "Search",
            status = "running",
            tier = null,
            elapsed = "12s",
            tool = "browser_use",
            activity = "opening page",
            turn = 4,
            agentName = null,
            summary = null,
            siblings = null,
            body = "still working",
        )
        assertEquals(cb.xml, AgentBus.renderChildResult(AgentBus.childResultPayload(cb)))
    }
}
