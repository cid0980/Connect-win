package com.cid0980.connectwin

import com.cid0980.connectwin.overlay.MahiruActivity
import com.cid0980.connectwin.overlay.MahiruState as M
import org.junit.Assert.*
import org.junit.Test

class MahiruTest {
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
