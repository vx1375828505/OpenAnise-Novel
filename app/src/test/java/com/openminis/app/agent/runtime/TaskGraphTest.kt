package com.ai.assistance.quro.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskGraphTest {

    @Test
    fun `dependent stays blocked until its dependency succeeds`() {
        val graph = TaskGraph()
        graph.add("A")
        graph.add("B", listOf("A"))
        assertEquals(TaskGraph.NodeState.READY, graph.state("A"))
        assertEquals(TaskGraph.NodeState.BLOCKED, graph.state("B"))

        assertEquals(listOf("B"), graph.finish("A", success = true))
        assertEquals(TaskGraph.NodeState.DONE, graph.state("A"))
        assertEquals(TaskGraph.NodeState.READY, graph.state("B"))
        assertTrue(graph.blocked().isEmpty())
    }

    @Test
    fun `failed dependency blocks the whole downstream subtree`() {
        val graph = TaskGraph()
        graph.add("A")
        graph.add("B", listOf("A"))
        graph.add("C", listOf("B"))
        graph.finish("A", success = false)
        assertEquals(TaskGraph.NodeState.FAILED, graph.state("A"))
        assertEquals(setOf("B", "C"), graph.blocked())
        assertTrue(graph.ready().isEmpty())
    }

    @Test
    fun `cyclic-looking or unknown deps block instead of starting`() {
        val graph = TaskGraph()
        graph.add("B", listOf("missing"))
        assertEquals(TaskGraph.NodeState.BLOCKED, graph.state("B"))
        graph.add("B", listOf("B"))
        assertEquals(TaskGraph.NodeState.BLOCKED, graph.state("B"))
    }

    @Test
    fun `independent task is ready immediately`() {
        val graph = TaskGraph()
        graph.add("solo")
        assertEquals(setOf("solo"), graph.ready())
    }
}
