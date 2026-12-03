package com.ai.assistance.quro.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedContextDigestTest {

    @Test
    fun `short context is unchanged`() {
        assertEquals("small brief", SharedContextDigest.compress("  small brief  "))
    }

    @Test
    fun `long context is bounded and marked`() {
        val raw = (1..2_000).joinToString("\n") { "paragraph $it" }
        val out = SharedContextDigest.compress(raw)
        assertTrue("bounded: ${out.length}", out.length <= SharedContextDigest.MAX_CHARS + 120)
        assertTrue(out.contains("[shared context trimmed:"))
        assertTrue(out.startsWith("paragraph 1\n"))
        assertTrue(out.endsWith("paragraph 2000"))
    }

    @Test
    fun `duplicate lines are collapsed before trimming`() {
        val raw = (1..100).joinToString("\n") { "same line" } + "\ntail"
        val out = SharedContextDigest.compress(raw)
        assertEquals("same line\ntail", out)
    }

    @Test
    fun `identical content shares one cached rendering`() {
        SharedContextDigest.clearForTest()
        val raw = (1..500).joinToString("\n") { "line $it" }
        val a = SharedContextDigest.shared("corr", raw)
        val b = SharedContextDigest.shared("corr", raw)
        assertTrue(a === b)
    }
}
