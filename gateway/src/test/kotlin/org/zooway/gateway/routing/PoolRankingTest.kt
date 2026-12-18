package org.zooway.gateway.routing

import org.zooway.common.routing.ChannelRouting.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import kotlin.random.Random

class PoolRankingTest {
    private val endpoints = listOf("a", "b", "reserve")
    private val members = mapOf("a" to Member(0,1.0), "b" to Member(0,1.0), "reserve" to Member(5,100.0))

    @Test
    fun `affinity cannot jump a priority or duplicate a candidate`() {
        for (sticky in endpoints) {
            val order = rankPool(CandidateOrder(endpoints, sticky), Policy(members,1.0,1.0,1.0), emptyMap(),emptyMap())
            assertEquals(endpoints.toSet(), order.toSet())
            assertEquals(3,order.size)
            assertEquals("reserve",order.last())
            if (sticky != "reserve") assertEquals(sticky,order.first())
        }
    }

    @Test
    fun `price TTFT and busy each move traffic without synchronizing all nodes`() {
        fun choices(policy: Policy, metrics: Map<String,Metric>, busy: Map<String,Double>): Int {
            val random = Random(147)
            return (1..2000).count { rankPool(CandidateOrder(endpoints),policy,metrics,busy,random).first() == "a" }
        }
        val measured = mapOf("a" to Metric("CNY",1.0,20.0,null),"b" to Metric("CNY",9.0,200.0,null))
        for (i in 0..2) {
            val weights = List(3) { if (it == i) 2.0 else 0.0 }
            val count = choices(Policy(members,weights[0],weights[1],weights[2]),measured,mapOf("a" to 0.1,"b" to 0.9))
            assertTrue(count in 1500..1900, "metric $i selected a $count times")
        }
        val dollars = measured + ("b" to Metric("USD",9.0,null,null))
        assertTrue(choices(Policy(members,1.0,1.0,0.0),dollars,emptyMap()) in 900..1100)
        assertTrue(choices(Policy(members + ("a" to Member(0,3.0)),0.0,0.0,0.0),emptyMap(),emptyMap()) in 1400..1590)
    }
}
