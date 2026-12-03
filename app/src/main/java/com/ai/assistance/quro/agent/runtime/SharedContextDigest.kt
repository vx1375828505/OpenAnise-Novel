package com.ai.assistance.quro.agent.runtime

import java.util.concurrent.ConcurrentHashMap

/**
 * S3 shared-context guard.
 *
 * Every delegation carries the parent-supplied `context` verbatim, so N
 * siblings that each receive the same long context multiply it by N in the
 * token bill. This keeps ONE bounded rendering per (correlationId, content)
 * and hands every sibling that exact string: siblings share the same text
 * instead of each growing their own copy, and the copy is capped.
 *
 * The trim policy mirrors the existing compaction contract (keep the
 * beginning and the most recent end, drop the middle, annotate the cut) and
 * runs in the delegate path — [com.ai.assistance.quro.agent.jobs.HelperRunner]
 * — not in the chat loop.
 */
object SharedContextDigest {

    /** Roughly 2K tokens of context per delegation, shared by all siblings. */
    const val MAX_CHARS = 8_000
    const val HEAD_SHARE = 0.6

    private val cache = ConcurrentHashMap<String, String>()

    /** Bounded, de-duplicated context; short inputs are returned unchanged. */
    fun compress(raw: String): String {
        val text = raw.trim()
        if (text.length <= MAX_CHARS) return text
        val lines = text.lines()
        val seen = HashSet<String>()
        val unique = lines.filter { line ->
            val key = line.trim()
            key.isEmpty() || seen.add(key)
        }
        val deduped = unique.joinToString("\n")
        if (deduped.length <= MAX_CHARS) return deduped
        val headBudget = (MAX_CHARS * HEAD_SHARE).toInt()
        val tailBudget = MAX_CHARS - headBudget
        val head = deduped.take(headBudget).substringBeforeLast('\n', deduped.take(headBudget))
        val tailStart = (deduped.length - tailBudget).coerceAtLeast(head.length)
        val tail = deduped.substring(tailStart).substringAfter('\n', deduped.substring(tailStart))
        val omitted = deduped.length - head.length - tail.length
        return buildString {
            append(head)
            append("\n… [shared context trimmed: ").append(omitted).append(" chars] …\n")
            append(tail)
        }
    }

    /**
     * Corpus shared by siblings of one delegation thread. Identical content
     * yields the identical cached string, so the shared-prefix caches of the
     * providers can hit across siblings too.
     */
    fun shared(correlationId: String?, raw: String): String {
        val key = (correlationId ?: "") + '\u0000' + raw.hashCode() + '\u0000' + raw.length
        return cache.getOrPut(key) { compress(raw) }
    }

    fun clearForTest() = cache.clear()
}
