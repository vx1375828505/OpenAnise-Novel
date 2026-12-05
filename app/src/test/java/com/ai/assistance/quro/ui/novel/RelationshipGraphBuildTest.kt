package com.ai.assistance.quro.ui.novel

import com.ai.assistance.quro.core.novel.graph.NovelRelationship
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-novel-graph-v2] buildGraph 的去重与双向合并语义。
 *
 * 数据层允许同一对人物被登记两次（A→B、B→A），画布只能出现一条线；
 * 这条约束此前只写在注释里，实现漏了反向合并，正反向会叠成一条看不出方向的线。
 * 用源码级单测把语义钉住：改坏了这里，画布方向箭头就失去依据。
 */
class RelationshipGraphBuildTest {

    private fun rel(from: String, to: String, type: String = "盟友", strength: Int = 3) =
        NovelRelationship(
            id = "$from-$to",
            workId = "w1",
            fromName = from,
            toName = to,
            type = type,
            strength = strength,
        )

    @Test
    fun `同向重复登记只留一条边`() {
        val (nodes, edges) = buildGraph(listOf(rel("甲", "乙"), rel("甲", "乙", type = "师徒")))
        assertEquals(1, edges.size)
        assertEquals("盟友", edges[0].label)
        assertFalse(edges[0].bidirectional)
        assertEquals(2, nodes.size)
    }

    @Test
    fun `反向登记合并为一条双向边`() {
        val (nodes, edges) = buildGraph(listOf(rel("甲", "乙"), rel("乙", "甲", type = "仇敌")))
        assertEquals("forward + reverse must collapse into one edge", 1, edges.size)
        assertTrue("merged edge must be flagged bidirectional", edges[0].bidirectional)
        assertEquals(2, nodes.size)
    }

    @Test
    fun `空端点的脏数据被丢弃`() {
        val (nodes, edges) = buildGraph(listOf(rel("甲", ""), rel("", "乙"), rel("丙", "丁")))
        assertEquals(1, edges.size)
        assertEquals(setOf("丙", "丁"), nodes.map { it.id }.toSet())
    }

    @Test
    fun `度数等于该人物参与的关系数`() {
        val (nodes, _) = buildGraph(
            listOf(rel("甲", "乙"), rel("甲", "丙"), rel("乙", "丙")),
        )
        val byId = nodes.associate { it.id to it.degree }
        assertEquals(2, byId["甲"])
        assertEquals(2, byId["乙"])
        assertEquals(2, byId["丙"])
    }

    @Test
    fun `强度被夹到 1 到 5`() {
        val (_, edges) = buildGraph(listOf(rel("甲", "乙", strength = 9), rel("丙", "丁", strength = 0)))
        assertEquals(2, edges.size)
        assertTrue(edges.all { it.strength in 1..5 })
    }
}
