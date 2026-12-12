package com.cid0980.connectwin.realtime

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameMathTest {

    @Test
    fun parseRegion_valid() {
        assertArrayEquals(intArrayOf(10, 20, 300, 400), FrameMath.parseRegion("10, 20,300 ,400"))
    }

    @Test
    fun parseRegion_rejectsBadInput() {
        assertNull(FrameMath.parseRegion(null))
        assertNull(FrameMath.parseRegion(""))
        assertNull(FrameMath.parseRegion("1,2,3"))
        assertNull(FrameMath.parseRegion("a,b,c,d"))
        assertNull(FrameMath.parseRegion("0,0,0,10"))
    }

    @Test
    fun mapRegion_scalesPhysicalToFrame() {
        // 1080x2400 physical, 720x1600 frame (scale 2/3)
        val m = FrameMath.mapRegion(intArrayOf(540, 1200, 300, 600), 1080, 2400, 720, 1600)
        assertArrayEquals(intArrayOf(360, 800, 200, 400), m)
    }

    @Test
    fun mapRegion_clampsToFrame() {
        val m = FrameMath.mapRegion(intArrayOf(1000, 2300, 500, 500), 1080, 2400, 720, 1600)
        assertTrue(m[0] + m[2] <= 720)
        assertTrue(m[1] + m[3] <= 1600)
        assertTrue(m[2] >= 1 && m[3] >= 1)
    }

    @Test
    fun clampRegion_staysOnScreen() {
        assertArrayEquals(intArrayOf(1000, 2300, 80, 100),
            FrameMath.clampRegion(intArrayOf(1000, 2300, 500, 500), 1080, 2400))
    }

    @Test
    fun unchanged_onlyForSameNonNegativeSeq() {
        assertTrue(FrameMath.isUnchanged(5L, 5L))
        assertFalse(FrameMath.isUnchanged(4L, 5L))
        assertFalse(FrameMath.isUnchanged(null, 5L))
        assertFalse(FrameMath.isUnchanged(-1L, -1L))
        assertFalse(FrameMath.isUnchanged(5L, -1L))
    }

    @Test
    fun etag_matchesOnlySameSeqAndKey() {
        val tag = FrameMath.etag(9L, "540:65:full:jpg")
        assertTrue(FrameMath.matchesEtag(tag, 9L, "540:65:full:jpg"))
        assertTrue(FrameMath.matchesEtag("\"x\", $tag", 9L, "540:65:full:jpg"))
        assertFalse(FrameMath.matchesEtag(tag, 10L, "540:65:full:jpg"))
        assertFalse(FrameMath.matchesEtag(tag, 9L, "720:65:full:jpg"))
        assertFalse(FrameMath.matchesEtag(null, 9L, "540:65:full:jpg"))
        assertEquals(tag, FrameMath.etag(9L, "540:65:full:jpg"))
    }
}
