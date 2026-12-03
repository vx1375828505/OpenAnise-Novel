package com.ai.assistance.quro.agent.runtime

/**
 * S3 task DAG.
 *
 * A task becomes runnable only when every dependency finished successfully.
 * A failed/cancelled dependency puts all its transitive dependents into
 * [NodeState.BLOCKED] — they are never started and can be queried
 * ([blocked]) so the control agent can report why work is missing instead of
 * waiting forever.
 *
 * Thread-safe and dependency-free so the registry can call it from any
 * completion path and unit tests can drive it directly.
 */
class TaskGraph {

    enum class NodeState { BLOCKED, READY, DONE, FAILED }

    private data class Node(
        val id: String,
        val dependencies: MutableSet<String>,
        var state: NodeState,
    )

    private val nodes = LinkedHashMap<String, Node>()
    private val lock = Any()

    fun add(id: String, dependsOn: Collection<String> = emptyList()) {
        synchronized(lock) {
            // A self- or unknown dependency must block, never silently start.
            val deps = dependsOn.filter { it.isNotBlank() }.toMutableSet()
            val blocked = deps.any { nodes[it]?.state == NodeState.FAILED || nodes[it]?.state == NodeState.BLOCKED }
            nodes[id] = Node(
                id = id,
                dependencies = deps,
                state = when {
                    blocked -> NodeState.BLOCKED
                    deps.isEmpty() -> NodeState.READY
                    deps.all { nodes[it]?.state == NodeState.DONE } -> NodeState.READY
                    else -> NodeState.BLOCKED
                },
            )
        }
    }

    /**
     * Marks [id] terminal and releases dependents. Returns the ids that became
     * READY because of this completion (empty on failure, where dependents are
     * blocked instead).
     */
    fun finish(id: String, success: Boolean): List<String> {
        synchronized(lock) {
            val node = nodes[id] ?: return emptyList()
            node.state = if (success) NodeState.DONE else NodeState.FAILED
            val released = mutableListOf<String>()
            for (other in nodes.values) {
                if (id !in other.dependencies) continue
                when {
                    !success -> other.state = NodeState.BLOCKED
                    other.state == NodeState.BLOCKED &&
                        other.dependencies.all { nodes[it]?.state == NodeState.DONE } -> {
                        other.state = NodeState.READY
                        released += other.id
                    }
                }
            }
            if (!success) blockTransitively(id, HashSet())
            return released
        }
    }

    private fun blockTransitively(id: String, seen: MutableSet<String>) {
        if (!seen.add(id)) return
        for (other in nodes.values) {
            if (id in other.dependencies) {
                other.state = NodeState.BLOCKED
                blockTransitively(other.id, seen)
            }
        }
    }

    fun state(id: String): NodeState? = synchronized(lock) { nodes[id]?.state }

    fun blocked(): Set<String> = synchronized(lock) {
        nodes.values.filter { it.state == NodeState.BLOCKED }.map { it.id }.toSet()
    }

    fun ready(): Set<String> = synchronized(lock) {
        nodes.values.filter { it.state == NodeState.READY }.map { it.id }.toSet()
    }

    fun dependenciesOf(id: String): Set<String> =
        synchronized(lock) { nodes[id]?.dependencies?.toSet().orEmpty() }

    fun clear() = synchronized(lock) { nodes.clear() }
}
