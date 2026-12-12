package com.cid0980.connectwin.realtime

/**
 * Pure helpers for the frame path (no Android types, so they run in JVM unit tests).
 *
 * Regions are always given in PHYSICAL screen pixels as "x,y,w,h" (the same
 * meaning the accessibility screenshot always used). The fast-capture frame is
 * usually smaller than the physical screen, so a region has to be mapped onto it.
 */
object FrameMath {

    /** Parses "x,y,w,h". Returns null for blank or malformed input. */
    fun parseRegion(region: String?): IntArray? {
        if (region.isNullOrBlank()) return null
        val parts = region.split(",").map { it.trim().toIntOrNull() ?: return null }
        if (parts.size != 4) return null
        if (parts[2] <= 0 || parts[3] <= 0) return null
        return parts.toIntArray()
    }

    /**
     * Clamp a physical region to the physical screen, then map it into a frame of
     * [frameW] x [frameH]. Returns [x, y, w, h] in frame pixels, every value inside
     * the frame and w/h at least 1.
     */
    fun mapRegion(region: IntArray, physW: Int, physH: Int, frameW: Int, frameH: Int): IntArray {
        val pw = if (physW > 0) physW else frameW
        val ph = if (physH > 0) physH else frameH
        val x = region[0].coerceIn(0, pw - 1)
        val y = region[1].coerceIn(0, ph - 1)
        val w = region[2].coerceIn(1, pw - x)
        val h = region[3].coerceIn(1, ph - y)
        val sx = frameW.toDouble() / pw
        val sy = frameH.toDouble() / ph
        val fx = (x * sx).toInt().coerceIn(0, frameW - 1)
        val fy = (y * sy).toInt().coerceIn(0, frameH - 1)
        val fw = Math.round(w * sx).toInt().coerceIn(1, frameW - fx)
        val fh = Math.round(h * sy).toInt().coerceIn(1, frameH - fy)
        return intArrayOf(fx, fy, fw, fh)
    }

    /** The physical region actually covered after clamping (what the agent should map against). */
    fun clampRegion(region: IntArray, physW: Int, physH: Int): IntArray {
        val x = region[0].coerceIn(0, physW - 1)
        val y = region[1].coerceIn(0, physH - 1)
        return intArrayOf(x, y, region[2].coerceIn(1, physW - x), region[3].coerceIn(1, physH - y))
    }

    /**
     * "Skip unchanged frames": true when the caller already holds frame [currentSeq].
     * Only meaningful for the fast-capture source, whose seq advances on every new
     * frame; the accessibility source has no seq (-1) and is never "unchanged".
     */
    fun isUnchanged(sinceSeq: Long?, currentSeq: Long): Boolean =
        sinceSeq != null && sinceSeq >= 0 && currentSeq >= 0 && sinceSeq == currentSeq

    /** Weak ETag for a frame at given encode settings. */
    fun etag(seq: Long, key: String): String = "W/\"cw-$seq-${key.hashCode().toUInt().toString(16)}\""

    /** Extracts the seq from an If-None-Match value produced by [etag] for the same key. */
    fun matchesEtag(ifNoneMatch: String?, seq: Long, key: String): Boolean {
        if (ifNoneMatch.isNullOrBlank() || seq < 0) return false
        val want = etag(seq, key)
        return ifNoneMatch.split(",").any { it.trim() == want || it.trim() == want.removePrefix("W/") }
    }
}
