package com.cid0980.connectwin

import com.cid0980.connectwin.overlay.Motion
import org.junit.Assert.*
import org.junit.Test

class MotionTest {
    @Test fun easingIsMonotoneWithSoftEndpoints() {
        assertEquals(0f, Motion.ease(-.4f), 0f)
        assertEquals(1f, Motion.ease(1.3f), 0f)
        assertTrue(Motion.ease(.05f) < .01f)
        assertTrue(Motion.ease(.95f) > .99f)
        for (i in 1..100) assertTrue(Motion.ease(i/100f) >= Motion.ease((i-1)/100f))
    }
    @Test fun silentClipEdgesAreClosed() {
        val t = "00329100"
        assertEquals(0, Motion.sample(t, -1))
        assertEquals(0, Motion.sample(t, 39))
        assertEquals(32, Motion.sample(t, 40))
        assertEquals(91, Motion.sample(t, 119))
        assertEquals(0, Motion.sample(t, 120))
        assertEquals(0, Motion.sample(t, 9000))
    }
    @Test fun lipResponseIndependentOfFrameRate() {
        val a = Motion.approach(1f, 0f, 60, 50f)
        val b = Motion.approach(Motion.approach(1f,0f,30,50f),0f,30,50f)
        assertEquals(a,b,.001f)
        assertTrue(a in .1f.. .5f)
        assertEquals(0f, Motion.approach(a,0f,450,50f),0f)
    }
    @Test fun eyelidsOpenAndCloseProgressively() {
        assertTrue(Motion.blink(2140) in .1f.. .9f)
        assertEquals(1f, Motion.blink(2190),0f)
        assertEquals(0f, Motion.blink(2350),0f)
        assertEquals(Motion.blink(2140), Motion.blink(14040),0f)
    }
}
