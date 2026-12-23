package com.github.voxqon.xposed.autoflow.engine

import org.junit.Assert.*
import org.junit.Test

class BoundedDecisionTraceTest {
    private fun entry(id: String, n: Int, reason: String = "waiting") = BoundedDecisionTrace.Entry(
        id, n.toLong(), n.toLong(), 1, "wifi", "broadcast", listOf(false), "blocked", reason,
    )

    @Test fun keepsTwentyPerRuleAndEvictsOldestOverall() {
        val trace = BoundedDecisionTrace(perRuleLimit = 20, totalLimit = 24)
        repeat(21) { trace.append(entry("a", it, "reason-$it")) }
        assertEquals(20, trace.forRule("a").size)
        assertEquals("reason-1", trace.forRule("a").first().reason)
        repeat(5) { trace.append(entry("b", 100 + it, "b-$it")) }
        assertEquals(24, trace.snapshot().size)
        assertEquals(19, trace.forRule("a").size)
        assertEquals("reason-2", trace.forRule("a").first().reason)
    }

    @Test fun mergesUnchangedPeriodicDecisionsWithinWindow() {
        val trace = BoundedDecisionTrace()
        assertTrue(trace.append(entry("a", 1)))
        assertFalse(trace.append(entry("a", 500)))
        assertTrue(trace.append(entry("a", 1_500)))
        assertEquals(2, trace.forRule("a").size)
    }
}
