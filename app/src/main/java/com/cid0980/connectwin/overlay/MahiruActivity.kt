package com.cid0980.connectwin.overlay

/** In-process only. No loopback traffic, tokens, request bodies or audit parsing. */
object MahiruActivity {
    @Volatile var state = MahiruState.State()
        private set
    private val probes = setOf("/status", "/health", "/agent/status", "/admin/audit", "/capture/status", "/gui/touch/state")

    @Synchronized fun record(path: String, code: Int, now: Long = System.currentTimeMillis()) {
        if (path in probes || path.startsWith("/bench/")) return
        val kind = when {
            code >= 400 -> "error"
            path == "/run" || path.startsWith("/jobs/") -> "command"
            path.endsWith("set-text") || path.endsWith("/type") -> "type"
            path.endsWith("/key") -> "keys"
            path == "/shot" || path.endsWith("/screenshot") -> "screenshot"
            path.startsWith("/files/") -> "files"
            path.startsWith("/apps/") -> "browser"
            path.endsWith("clipboard") -> "clipboard"
            path.startsWith("/gui/") || path.startsWith("/touch_") || path == "/ui/click" -> "click"
            path.startsWith("/ui/") -> "window"
            else -> "other"
        }
        val event = MahiruState.Event(now, now, kind, path.take(48), code < 400, code)
        state = MahiruState.State(events = listOf(event))
    }
}
