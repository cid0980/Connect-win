package com.cid0980.connectwin

import com.cid0980.connectwin.overlay.ReactionGate
import org.junit.Assert.*
import org.junit.Test

class ReactionGateTest {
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
        gate.action(100)
        gate.action(300)
        assertEquals(100L, gate.startedAt)
        assertNull(gate.touch(7100))
        assertEquals(-1L, gate.completedAt)
        gate.done(7200)
        gate.done(7300)
        assertEquals(7200L, gate.completedAt)
        gate.action(8000)
        assertEquals(ReactionGate.Hint.WAIT, gate.touch(8100))
        gate.done(8200)
        assertEquals(8200L, gate.completedAt)
    }
}
