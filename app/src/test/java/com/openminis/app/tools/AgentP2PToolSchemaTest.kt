package com.openminis.app.tools

import com.ai.assistance.quro.agent.runtime.AgentRuntimeConfig
import com.ai.assistance.quro.tools.AgentTools
import com.ai.assistance.quro.tools.AgentSendTool
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AgentP2PToolSchemaTest {

    private var savedDepth = AgentRuntimeConfig.maxDelegationDepth
    private var savedHops = AgentRuntimeConfig.maxHops

    @Before
    fun setUp() {
        savedDepth = AgentRuntimeConfig.maxDelegationDepth
        savedHops = AgentRuntimeConfig.maxHops
        AgentRuntimeConfig.maxDelegationDepth = 1
    }

    @After
    fun tearDown() {
        AgentRuntimeConfig.maxDelegationDepth = savedDepth
        AgentRuntimeConfig.maxHops = savedHops
    }

    @Test
    fun `helpers get agent_send but not delegation at depth one`() {
        val helper = AgentTools.makeAgentTools(isHelper = true, delegateEnabled = true).map { it.name }
        assertTrue(AgentSendTool.NAME in helper)
        assertFalse("subagent_task" in helper)
        val parent = AgentTools.makeAgentTools(isHelper = false, delegateEnabled = true).map { it.name }
        assertFalse(AgentSendTool.NAME in parent)
        assertTrue("subagent_task" in parent)
    }

    @Test
    fun `delegation depth is configurable and stops at the cap`() {
        AgentRuntimeConfig.maxDelegationDepth = 2
        val depthOne = AgentTools.makeAgentTools(isHelper = true, helperDepth = 1, delegateEnabled = true)
            .map { it.name }
        assertTrue("depth 1 may delegate when the cap is 2", "subagent_task" in depthOne)
        val depthTwo = AgentTools.makeAgentTools(isHelper = true, helperDepth = 2, delegateEnabled = true)
            .map { it.name }
        assertFalse("depth 2 is the cap", "subagent_task" in depthTwo)
    }

    @Test
    fun `config clamps hostile values`() {
        AgentRuntimeConfig.maxDelegationDepth = 99
        assertTrue(AgentRuntimeConfig.maxDelegationDepth <= 4)
        AgentRuntimeConfig.maxHops = 0
        assertTrue(AgentRuntimeConfig.maxHops >= 1)
    }
}
