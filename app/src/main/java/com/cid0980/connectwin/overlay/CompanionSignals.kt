package com.cid0980.connectwin.overlay

/** Only monotonic times, never coordinates or screen content. */
class ReactionGate {
    // Session counters only; no raw events, identifiers, locations or app names.
    private var physical = 0L
    private var unconfirmed = 0L
    private var hints = 0L
    private var lastDown = -1L
    @Synchronized fun counts() = mapOf("physical" to physical, "unconfirmed" to unconfirmed, "hints" to hints)

    // Android can redact the tool on ACTION_OUTSIDE. A non-virtual touchscreen
    // is still positive evidence. Never infer a user from a cancelled swipe.
    fun isPhysical(id: Int, touchscreen: Boolean, virtual: Boolean?, finger: Boolean,
                   unknownTool: Boolean, hardwareScreen: Boolean): Boolean =
        id > 0 && touchscreen && virtual != true &&
            (finger || (unknownTool && virtual == false && hardwareScreen))

    private var controlAt = -1L
    private var controlUntil = 0L
    private var nextHint = 0L
    private var recentUntil = 0L
    private var lastHint = -60_000L
    private var lastDone = -30_000L
    private var taskUntil = -1L
    @Volatile var startedAt = -1L
        private set
    @Volatile var completedAt = -1L
        private set

    @Synchronized fun gesture(now: Long, duration: Long) {
        val end = now + duration.coerceIn(0L, 60_000L)
        // Preserve a real finger down queued during a stream of overlapping gestures.
        if (now >= controlUntil) controlAt = now
        controlUntil = maxOf(controlUntil, end + 4000L)
        action(now, end - now + 6000L)
    }
    @Synchronized fun action(now: Long, ttl: Long = 6000L) {
        if (now >= recentUntil) {
            lastHint = -60_000L
            nextHint = 0L
        }
        recentUntil = maxOf(now + ttl, recentUntil)
    }
    // Activity and heartbeat renew motion only. Only gesture() arms touch hints.
    @Synchronized fun working(now: Long, ttl: Long) {
        if (now > taskUntil) startedAt = now
        taskUntil = now + ttl
        action(now, ttl)
    }
    @Synchronized fun stop() {
        controlAt = -1L
        controlUntil = 0L
        recentUntil = 0L
        taskUntil = -1L
    }
    @Synchronized fun completionReady(now: Long, delivered: Long): Boolean =
        completedAt >= 0 && completedAt != delivered && completedAt >= startedAt &&
            now - completedAt in 0..60_000 && !busy(now)

    enum class Hint { WAIT, REPEAT }
    @Synchronized fun busy(now: Long) = now < recentUntil
    @Synchronized fun touch(now: Long, ageMs: Long, physicalFinger: Boolean, down: Long = -1L): Hint? {
        // Ignore ambiguous devices and notifications queued behind a busy UI thread.
        if (ageMs !in 0L..350L || controlAt < 0L) return null
        val at = now - ageMs
        if (at < controlAt || now >= controlUntil) return null
        if (!physicalFinger) { unconfirmed++; return null }
        if (down >= 0 && down == lastDown) return null
        lastDown = down
        physical++
        if (at < nextHint) return null
        hints++
        val repeat = now - lastHint < 30_000L
        lastHint = now
        nextHint = now + if (repeat) 20_000L else 4500L
        return if (repeat) Hint.REPEAT else Hint.WAIT
    }
    @Synchronized fun done(now: Long) {
        val duplicate = taskUntil < 0 && now - lastDone < 30_000L
        stop()
        if (duplicate) return
        lastDone = now
        completedAt = now
    }
}

object CompanionSignals {
    val gate = ReactionGate()
    fun complete(now: Long) = gate.done(now)
}
