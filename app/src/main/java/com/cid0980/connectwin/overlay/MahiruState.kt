package com.cid0980.connectwin.overlay

import kotlin.math.abs
import kotlin.math.max

/**
 * The exact state machine ported from overlay_char.py `AgentBuddy._frame_for` / `_pull`.
 *
 * Windows reference:
 *   error   -> "error"
 *   command|type|keys -> ("busy","busy_a","busy_b")[int(now*7.0) % 3]
 *   screenshot|click|files|window|browser|clipboard|other -> "busy"
 *   idle    -> quiet_for > 25s ? "sleepy"
 *              : (int(now*1000) % 3400 < 150) ? "idle_blink"
 *              : "idle"
 *
 * Nothing here is invented — every threshold and colour below is lifted from
 * the Python so the phone character behaves identically to the desktop one.
 */
object MahiruState {

    /** Mirrors KIND_COLOR in overlay_char.py. Int, because Android Colour is Int. */
    val KIND_COLOR: Map<String, Int> = mapOf(
        "command" to 0xFF2F9E66.toInt(),
        "screenshot" to 0xFF3B82F6.toInt(),
        "click" to 0xFFD97706.toInt(),
        "type" to 0xFF8B5CF6.toInt(),
        "keys" to 0xFF8B5CF6.toInt(),
        "files" to 0xFF0D9488.toInt(),
        "window" to 0xFF64748B.toInt(),
        "browser" to 0xFFEA580C.toInt(),
        "clipboard" to 0xFF64748B.toInt(),
        "other" to 0xFF64748B.toInt(),
        "error" to 0xFFDC2626.toInt(),
        "idle" to 0xFF94A3B8.toInt(),
    )

    /** Where the baked scene starts, below the live bubble band (BAND_H). */
    const val BAND_H = 50f
    const val CANVAS_W = 300f
    const val CANVAS_H = 254f

    /** Quiet time before she dozes off. */
    const val SLEEPY_AFTER_MS = 25_000L
    /** Blink window: 150 ms out of every 3400 ms. */
    const val BLINK_PERIOD_MS = 3_400L
    const val BLINK_LENGTH_MS = 150L
    /** Typing cycle advances at 7 Hz. */
    const val TYPING_HZ = 7.0
    /** An error stays on her face for this long. */
    const val ERROR_HOLD_MS = 8_000L
    /** An action counts as "recent" (busy) for this long. */
    const val RECENT_MS = 6_000L
    /** Repaint interval — TICK_MS = 110 in the Python. */
    const val TICK_MS = 110L

    /** One line of the bridge audit feed. */
    data class Event(
        val id: Long,
        val ts: Long,
        val kind: String,
        val text: String = "",
        val ok: Boolean = true,
        /** HTTP status when ok is false — printed in the error bubble. */
        val status: Int? = null,
    )

    data class State(
        val busy: Int = 0,
        val events: List<Event> = emptyList(),
    )

    // Always start a resize from the rendered width, not the unclamped preference.
    fun resizedWidth(start: Int, delta: Float, base: Int, minimum: Int): Int {
        val limit = (base * 0.85f).toInt().coerceAtLeast(1)
        return (start + delta).toInt().coerceIn(minimum.coerceIn(1, limit), limit)
    }

    fun nextSize(fraction: Float) = when {
        fraction < 0.44f -> 0.48f
        fraction < 0.62f -> 0.68f
        else -> 0.32f
    }

    private val poses = listOf("idle", "idle_blink", "busy", "busy_a", "busy_b", "sleepy", "error")
    fun preview(elapsed: Long): String? = if (elapsed in 0L until 14000L)
        poses[(elapsed / 2000).toInt()] else null

    fun frameFor(mode: String, nowMs: Long, lastEventTs: Long): String = when {
        mode == "error" -> "error"
        mode == "command" || mode == "type" || mode == "keys" ->
            listOf("busy", "busy_a", "busy_b")[((nowMs / 1000.0 * TYPING_HZ).toLong() % 3).toInt()]
        mode in setOf("screenshot", "click", "files", "window", "browser", "clipboard", "other") -> "busy"
        else -> {
            val quietFor = nowMs - lastEventTs
            when {
                quietFor > SLEEPY_AFTER_MS -> "sleepy"
                nowMs % BLINK_PERIOD_MS < BLINK_LENGTH_MS -> "idle_blink"
                else -> "idle"
            }
        }
    }

    /**
     * Resolve the current mode from a bridge state snapshot.
     * Ported from `_pull`: error wins, then "recent activity", else idle.
     */
    fun modeFor(state: State, nowMs: Long): String {
        val ev = state.events.lastOrNull() ?: return "idle"
        if (!ev.ok && nowMs - ev.ts < ERROR_HOLD_MS) return "error"
        val recent = state.busy > 0 || (nowMs - ev.ts) < RECENT_MS
        return if (recent) ev.kind.ifBlank { "other" } else "idle"
    }

    /** "3m ago" style stamp for the idle bubble, mirroring _ago(). */
    fun ago(seconds: Int): String = when {
        seconds < 60 -> "${max(seconds, 0)}s ago"
        seconds < 3600 -> "${seconds / 60}m ago"
        else -> "${seconds / 3600}h ago"
    }

    fun statusColor(mode: String): Int = KIND_COLOR[mode] ?: KIND_COLOR["idle"]!!

    /** Mirrors KIND_LABEL in overlay_char.py */
    val KIND_LABEL = mapOf(
        "command" to "running a command",
        "screenshot" to "looking at the screen",
        "click" to "clicking",
        "type" to "typing",
        "keys" to "pressing keys",
        "files" to "moving files",
        "window" to "arranging windows",
        "browser" to "using the browser",
        "clipboard" to "clipboard",
        "other" to "working",
        "error" to "something failed",
        "idle" to "idle",
    )

    /** Human label shown beside the coloured dot (upper-cased, like the Python). */
    fun statusLabel(mode: String): String = (KIND_LABEL[mode] ?: "working").uppercase()

    /**
     * ±1 px shiver on error frames at 20 Hz.
     * "if mode == 'error': coords(... 1 if int(time.time()*20) % 2 else -1)"
     */
    fun shiverOffset(mode: String, nowMs: Long): Float =
        if (mode == "error") {
            if ((nowMs / 50L) % 2 == 0L) 1f else -1f
        } else 0f

    fun clampDrag(x: Float, y: Float, w: Float, h: Float, screenW: Int, screenH: Int): Pair<Float, Float> {
        val nx = x.coerceIn(0f, max(0f, screenW - w))
        val ny = y.coerceIn(0f, max(0f, screenH - h))
        return nx to ny
    }

    fun nearlyEqual(a: Float, b: Float, eps: Float = 0.5f) = abs(a - b) < eps
}
