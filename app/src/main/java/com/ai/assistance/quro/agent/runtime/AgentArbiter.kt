package com.ai.assistance.quro.agent.runtime

/**
 * S3 arbiter: the `convergence.md` P0–P4 rules as code.
 *
 * The arbiter NEVER decides on the user's behalf. It only:
 *  1. de-duplicates findings that share a key (type + object + locator),
 *     keeping the higher severity and the union of the evidence;
 *  2. resolves same-key contradictions by the authority chain
 *     P0 user > P1 final text > P2 material > P3 ledger/relations > P4 outline,
 *     then by severity ("同定级取高"), then by locator-bearing evidence,
 *     then by confidence;
 *  3. escalates what the chain cannot settle — including three rounds without
 *     convergence — as a [PendingUserDecision] carrying BOTH sides' evidence.
 *
 * The control agent remains the only actor that writes anything.
 */
enum class Authority(val p: Int) {
    P0_USER(0),
    P1_FINAL_TEXT(1),
    P2_MATERIAL(2),
    P3_LEDGER(3),
    P4_OUTLINE(4),
}

enum class FindingSeverity(val rank: Int) {
    INFO(0),
    WARN(1),
    BLOCKING(2),
}

data class Finding(
    /** type + object + locator; findings with the same key are one issue. */
    val key: String,
    val statement: String,
    val authority: Authority = Authority.P2_MATERIAL,
    val severity: FindingSeverity = FindingSeverity.WARN,
    val evidence: List<String> = emptyList(),
    val confidence: Double = 0.0,
    /** quote locator such as "ch.12 ¶3" or "character.lin.field"; "" if none. */
    val locator: String = "",
)

data class PendingUserDecision(
    val key: String,
    val question: String,
    val authorityClause: String,
    val sideA: String,
    val sideB: String,
    val evidenceA: List<String>,
    val evidenceB: List<String>,
)

data class ArbitrationResult(
    val accepted: List<Finding>,
    val pendingUser: List<PendingUserDecision>,
    val dedupedCount: Int,
)

object AgentArbiter {

    const val MAX_ROUNDS = 3

    /** convergence.md §5: < 5 % length delta between consecutive rounds. */
    const val CONVERGENCE_SHARE = 0.05

    fun dedupe(findings: List<Finding>): List<Finding> {
        val byKey = LinkedHashMap<String, Finding>()
        for (f in findings) {
            val existing = byKey[f.key]
            byKey[f.key] = if (existing == null) f else merge(existing, f)
        }
        return byKey.values.toList()
    }

    /** Same key: higher severity wins, evidence is unioned, best confidence kept. */
    private fun merge(a: Finding, b: Finding): Finding {
        val winner = when {
            b.severity.rank > a.severity.rank -> b
            b.severity.rank < a.severity.rank -> a
            b.confidence > a.confidence -> b
            else -> a
        }
        return winner.copy(
            evidence = (a.evidence + b.evidence).distinct(),
            confidence = maxOf(a.confidence, b.confidence),
            locator = a.locator.ifBlank { b.locator },
        )
    }

    fun arbitrate(findings: List<Finding>): ArbitrationResult {
        val accepted = mutableListOf<Finding>()
        val pending = mutableListOf<PendingUserDecision>()
        var mergedAway = 0
        for ((key, group) in findings.groupBy { it.key }) {
            // Identical statements collapse (evidence union); DIFFERENT
            // statements under one key are a real contradiction and must go
            // through the authority chain instead of being silently merged.
            val sides = group.groupBy { it.statement }.values.map { same ->
                same.reduce { a, b -> merge(a, b) }
            }
            mergedAway += group.size - sides.size
            val decision = resolve(sides)
            if (decision == null) {
                val pair = sides.sortedWith(comparator).take(2)
                val a = pair.getOrNull(0) ?: continue
                val b = pair.getOrNull(1) ?: continue
                pending += PendingUserDecision(
                    key = key,
                    question = "「${a.key}」存在无法自动裁决的冲突，请选择以哪一方为准。",
                    authorityClause = "convergence §2.5 / §6：同权威、同定级、证据强度仍持平 → 升级用户",
                    sideA = a.statement,
                    sideB = b.statement,
                    evidenceA = a.evidence,
                    evidenceB = b.evidence,
                )
            } else {
                accepted += decision
            }
        }
        return ArbitrationResult(accepted, pending, mergedAway)
    }

    private val comparator: Comparator<Finding> =
        compareBy<Finding> { it.authority.p }
            .thenByDescending { it.severity.rank }
            .thenByDescending { it.locator.isNotBlank() }
            .thenByDescending { it.confidence }

    /** `null` means "cannot settle → escalate". */
    private fun resolve(group: List<Finding>): Finding? {
        if (group.size == 1) return group.first()
        val sorted = group.sortedWith(comparator)
        val best = sorted.first()
        val runnerUp = sorted[1]
        // P0 is absolute: a user instruction overrides every default rule.
        if (best.authority == Authority.P0_USER) return best
        val decisive = best.authority.p != runnerUp.authority.p ||
            best.severity.rank != runnerUp.severity.rank ||
            best.locator.isNotBlank() != runnerUp.locator.isNotBlank() ||
            best.confidence != runnerUp.confidence
        return if (decisive) best else null
    }

    /**
     * Identical findings across rounds collapse; the result reports whether the
     * last two rounds converged and escalates unresolved blocking items after
     * three rounds with the last two rounds' evidence.
     */
    fun evaluateRounds(rounds: List<List<Finding>>): ArbitrationResult {
        if (rounds.isEmpty()) return ArbitrationResult(emptyList(), emptyList(), 0)
        val last = arbitrate(rounds.last())
        val converged = rounds.size < 2 || converged(rounds[rounds.size - 2], rounds.last())
        if (converged || rounds.size < MAX_ROUNDS) return last
        val unresolved = last.pendingUser.toMutableList()
        val previous = arbitrate(rounds[rounds.size - 2])
        for (a in last.accepted.filter { it.severity == FindingSeverity.BLOCKING }) {
            val b = previous.accepted.firstOrNull { it.key == a.key } ?: continue
            if (b.statement == a.statement) continue
            unresolved += PendingUserDecision(
                key = a.key,
                question = "「${a.key}」连续 ${rounds.size} 轮未收敛，阻塞发布；请选择最终结论。",
                authorityClause = "convergence §5：3 轮后仍有阻断级未解决问题 → 待用户决策",
                sideA = a.statement,
                sideB = b.statement,
                evidenceA = a.evidence,
                evidenceB = b.evidence,
            )
        }
        if (unresolved.isEmpty() && rounds.size >= MAX_ROUNDS) {
            val top = last.accepted.firstOrNull { it.severity == FindingSeverity.BLOCKING }
            if (top != null) {
                unresolved += PendingUserDecision(
                    key = top.key,
                    question = "连续 ${rounds.size} 轮未收敛；请确认是否接受当前最优解。",
                    authorityClause = "convergence §5：第 3 轮后无论是否收敛都停止并注明",
                    sideA = top.statement,
                    sideB = "（上一轮无同键结论）",
                    evidenceA = top.evidence,
                    evidenceB = emptyList(),
                )
            }
        }
        return last.copy(pendingUser = unresolved)
    }

    /** convergence.md §5: character-count delta below 5 % means converged. */
    fun converged(previous: List<Finding>, current: List<Finding>): Boolean {
        val a = renderLength(previous)
        val b = renderLength(current)
        val base = maxOf(a, b)
        if (base == 0) return true
        return kotlin.math.abs(a - b) < (base * CONVERGENCE_SHARE).toInt().coerceAtLeast(1)
    }

    private fun renderLength(findings: List<Finding>): Int =
        findings.sumOf { it.statement.length + it.evidence.sumOf { e -> e.length } }
}
