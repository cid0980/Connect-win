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
        assertNull(gate.touch(0, 0, true))
        gate.action(10, 60_000)
        gate.gesture(100, 200)
        assertNull(gate.touch(420, 0, false))
        assertEquals(ReactionGate.Hint.WAIT, gate.touch(800, 0, true))
        assertNull(gate.touch(999, 0, true))
        gate.gesture(4800, 50)
        assertEquals(ReactionGate.Hint.REPEAT, gate.touch(5600, 0, true))
        assertNull(gate.touch(14000, 0, true))
        gate.stop()
        assertNull(gate.touch(34000, 0, true))
        assertEquals(-1L, gate.completedAt)
    }
    @Test fun freshWorkAndExplicitCompletionOnly() {
        val gate = ReactionGate()
        gate.working(100, 6000)
        gate.action(300)
        assertEquals(100L, gate.startedAt)
        assertNull(gate.touch(7100, 0, true))
        assertEquals(-1L, gate.completedAt)
        gate.done(7200)
        gate.done(7300)
        assertEquals(7200L, gate.completedAt)
        gate.working(8000, 6000)
        assertNull(gate.touch(8100, 0, true))
        gate.done(8200)
        assertEquals(8200L, gate.completedAt)
    }
    @Test fun backgroundActivityNeverArmsHints() {
        val gate = ReactionGate()
        gate.working(1, 90000)
        gate.action(300)
        assertTrue(gate.busy(900))
        assertNull(gate.touch(900, 0, true))
        gate.gesture(1000, 100)
        gate.working(5000, 90000)
        assertNull(gate.touch(5200, 0, true))
    }
    @Test fun syntheticDelayedAndUnknownTouchesStayQuiet() {
        val gate = ReactionGate()
        gate.gesture(100, 200)
        assertNull(gate.touch(900, 200, false))
        assertNull(gate.touch(1100, 0, false))
        assertNull(gate.touch(1400, 400, true))
        assertNull(gate.touch(1450, -1, true))
        assertEquals(ReactionGate.Hint.WAIT, gate.touch(1500, 10, true))
    }
    @Test fun overlappingGesturesAndStop() {
        val gate = ReactionGate()
        gate.gesture(50, 3000)
        gate.gesture(200, 40)
        assertNull(gate.touch(205, 0, false))
        // Real finger at t=180, delivered after a second injected gesture starts.
        assertEquals(ReactionGate.Hint.WAIT, gate.touch(220, 40, true))
        gate.stop()
        gate.working(3600, 90000)
        assertNull(gate.touch(5500, 0, true))
    }
    @Test fun physicalScreenWithRedactedToolStillCounts() {
        val g = ReactionGate()
        assertTrue(g.isPhysical(3, true, false, false, true, true))
        assertTrue(g.isPhysical(3, true, null, true, false, false))
        assertFalse(g.isPhysical(-1, true, false, true, false, true))
        assertFalse(g.isPhysical(0, true, null, false, true, false))
        assertFalse(g.isPhysical(3, true, true, true, false, true))
        assertFalse(g.isPhysical(3, false, false, true, false, true))
        assertFalse(g.isPhysical(3, true, null, false, true, false))
    }
    @Test fun outsideAndActivitySeeOneTouch() {
        val g = ReactionGate()
        g.gesture(100, 1400)
        assertNull(g.touch(110, 0, false, 101))
        assertEquals(ReactionGate.Hint.WAIT, g.touch(250, 0, true, 240))
        assertNull(g.touch(255, 5, true, 240))
        assertEquals(mapOf("physical" to 1L, "unconfirmed" to 1L, "hints" to 1L, "bridge" to 0L, "inferred" to 0L), g.counts())
    }
    @Test fun maskedIndependentDownDuringSwipe() {
        val g = ReactionGate()
        g.dispatch(100, 1350)
        assertNull(g.touch(130, 5, false, 125, true))
        assertNull(g.touch(160, 35, false, 125, true))
        assertEquals(ReactionGate.Hint.WAIT, g.touch(350, 0, false, 350, true))
        assertNull(g.touch(365, 15, false, 350, true))
        assertEquals(1L, g.counts()["inferred"])
        assertEquals(1L, g.counts()["bridge"])
    }
    @Test fun bridgeOnlyAndScheduledStrokesDoNotWarn() {
        val g = ReactionGate()
        g.dispatch(100, 2000, listOf(0L, 1200L))
        for (at in listOf(110L, 110L, 1310L, 1310L)) assertNull(g.touch(at, 0, false, at, true))
        g.dispatch(2600, 60)
        assertNull(g.touch(2630, 0, false, 2630, true))
        assertNull(g.touch(2650, 0, false, 2650, true))
        assertEquals(0L, g.counts()["hints"])
        g.stop()
        assertNull(g.touch(2900, 0, false, 2900, true))
    }
}
