package com.cid0980.connectwin.overlay

import kotlin.math.exp

/** Local monotonic time, independent of screen refresh and bridge request rate. */
internal object Motion {
    fun ease(fraction: Float): Float {
        val u = fraction.coerceIn(0f, 1f)
        return u * u * (3f - 2f * u)
    }

    fun sample(track: String, ms: Int): Int {
        if (ms < 0) return 0
        val i = ms / 40 * 2
        if (i + 1 >= track.length) return 0
        return track[i].digitToInt() * 10 + track[i + 1].digitToInt()
    }

    fun approach(value: Float, target: Float, dtMs: Long, response: Float): Float {
        val delta = (value - target) * exp(-dtMs.coerceAtLeast(0) / response)
        return if (kotlin.math.abs(delta) < .008f) target else target + delta
    }

    fun blink(ms: Long): Float {
        val phase = ms % 11900L
        val t = when {
            phase >= 9400 -> phase - 9400
            phase >= 5300 -> phase - 5300
            else -> phase - 2100
        }
        return ease(t / 85f) * (1f - ease((t - 105) / 120f))
    }
}
