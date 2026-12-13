package com.cid0980.connectwin

import com.cid0980.connectwin.overlay.MahiruActivity
import com.cid0980.connectwin.overlay.MahiruState as M
import org.junit.Assert.*
import org.junit.Test

class MahiruTest {
    @Test fun resizeUsesDisplayedPixels() {
        assertEquals(336, M.resizedWidth(336, -80f, 1080, 336))
        assertEquals(386, M.resizedWidth(336, 50f, 1080, 336))
        assertEquals(918, M.resizedWidth(800, 500f, 1080, 336))
        assertEquals(0.48f, M.nextSize(0.32f), 0.001f)
        assertEquals(0.32f, M.nextSize(0.68f), 0.001f)
    }
    private val now = 1797160000000L
    @Test fun probesDontResetTimers() {
        MahiruActivity.record("/ui/set-text", 200, now)
        MahiruActivity.record("/status", 200, now + 5000)
        assertEquals("type", M.modeFor(MahiruActivity.state, now + 5500))
        assertEquals("idle", M.modeFor(MahiruActivity.state, now + 6000))
        assertEquals("sleepy", M.frameFor("idle", now + 25001, now))
        MahiruActivity.record("/missing", 404, now)
        assertEquals("error", M.modeFor(MahiruActivity.state, now + 7999))
        assertEquals("idle", M.modeFor(MahiruActivity.state, now + 8000))
    }
    @Test fun typingAndPreview() {
        assertEquals(3, (0..9).map { M.frameFor("type", now + it * 110L, now) }.distinct().size)
        assertEquals(7, (0..6).map { M.preview(it * 2000L) }.distinct().size)
        assertEquals("error", M.preview(13999))
        assertNull(M.preview(14000))
    }
}
