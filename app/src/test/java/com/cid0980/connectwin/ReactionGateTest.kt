package com.cid0980.connectwin

import com.cid0980.connectwin.overlay.ReactionGate
import org.junit.Assert.*
import org.junit.Test

class ReactionGateTest {
    @Test fun commandsNeverGreetAndHeartbeatsOnlyRenew() {
        val g = ReactionGate()
        g.action(100)
        g.gesture(41000, 200)
        assertEquals(-1L, g.startedAt)
        g.working(50000, 90000)
        g.working(110000, 90000)
        g.action(150000)
        assertEquals(50000L, g.startedAt)
        assertFalse(g.busy(201000))
        assertEquals(-1L, g.completedAt)
        g.working(202000, 90000)
        assertEquals(202000L, g.startedAt)
    }
    @Test fun completionCanWaitButCannotReplayOrInterruptNewWork() {
        val g = ReactionGate()
        g.working(100, 90000)
        g.done(200)
        g.action(300)
        assertFalse(g.completionReady(500, -1))
        assertTrue(g.completionReady(8000, -1))
        g.done(8500)
        assertFalse(g.completionReady(9000, 200))
        assertFalse(g.completionReady(70000, -1))
        g.working(9100, 10000)
        g.stop()
        assertFalse(g.completionReady(9300, -1))
    }
    @Test fun ignoresBridgeGesturesAndLimitsRepeatedHints() {
        val gate = ReactionGate()
        assertNull(gate.touch(0))
        gate.action(10, 60_000)
        gate.gesture(100, 200)
        assertNull(gate.touch(420))
        assertEquals(ReactionGate.Hint.WAIT, gate.touch(600))
        assertNull(gate.touch(999))
        assertEquals(ReactionGate.Hint.REPEAT, gate.touch(5600))
        assertNull(gate.touch(14000))
        gate.stop()
        assertNull(gate.touch(34000))
        assertEquals(-1L, gate.completedAt)
    }
    @Test fun freshWorkAndExplicitCompletionOnly() {
        val gate = ReactionGate()
        gate.working(100, 6000)
        gate.action(300)
        assertEquals(100L, gate.startedAt)
        assertNull(gate.touch(7100))
        assertEquals(-1L, gate.completedAt)
        gate.done(7200)
        gate.done(7300)
        assertEquals(7200L, gate.completedAt)
        gate.working(8000, 6000)
        assertEquals(ReactionGate.Hint.WAIT, gate.touch(8100))
        gate.done(8200)
        assertEquals(8200L, gate.completedAt)
    }
}
