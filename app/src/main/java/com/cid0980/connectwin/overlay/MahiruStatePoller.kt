package com.cid0980.connectwin.overlay

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Feeds Mahiru from Connect-win's own bridge.
 *
 * The Windows original reads an in-process `get_state()` dict. On Android we're
 * in the same app but a different service, so we read the two endpoints
 * Connect-win actually exposes:
 *
 *   GET /admin/audit?lines=40 -> {"lines": ["16:04:12  GET /shot", ...]}
 *   GET /status               -> {"ok":true,"busy":0,...}   (agent_bridge shape)
 *
 * Audit lines are plain "HH:mm:ss  entry" strings. We map the HTTP verb+path
 * onto the same `kind` vocabulary overlay_char.py uses, so the frame selection
 * in MahiruState stays identical to the desktop.
 */
class MahiruStatePoller(
    private val baseUrl: String,
    private val token: String,
    private val intervalMs: Long = 1_200L,
) {
    private val pool = Executors.newSingleThreadExecutor()
    private val running = AtomicBoolean(false)
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Volatile private var last = MahiruState.State()

    fun snapshot(): MahiruState.State = last

    fun start() {
        if (baseUrl.isBlank()) return
        running.set(true)
        pool.execute {
            while (running.get()) {
                try {
                    pollOnce()
                } catch (_: Exception) {
                    // A failed poll just holds her current expression, exactly
                    // like a stalled Tk tick on the desktop build.
                }
                try { Thread.sleep(intervalMs) } catch (_: InterruptedException) { return@execute }
            }
        }
    }

    fun stop() {
        running.set(false)
        pool.shutdownNow()
    }

    private fun pollOnce() {
        val busy = try {
            getJson("$baseUrl/status")?.optInt("busy", 0) ?: 0
        } catch (_: Exception) { 0 }

        val lines = try {
            val root = getJson("$baseUrl/admin/audit?lines=40")
            root?.optJSONArray("lines")?.let { arr ->
                (0 until arr.length()).map { arr.optString(it, "") }.filter { it.isNotBlank() }
            } ?: emptyList()
        } catch (_: Exception) { emptyList() }

        val events = lines.mapIndexed { i, line -> parseLine(line, i.toLong()) }
        last = MahiruState.State(busy = busy, events = events)
    }

    /**
     * "16:04:12  GET /shot?max_width=800" -> Event(kind="screenshot", ...)
     * Falls back to the newest line being "other" so we never invent activity.
     */
    private fun parseLine(line: String, idx: Long): MahiruState.Event {
        val body = line.trim().removePrefix("\uFEFF")
        val afterTs = Regex("^\\d{1,2}:\\d{2}:\\d{2}\\s+").replace(body, "")
        val verb = afterTs.substringBefore(' ').uppercase(Locale.US)
        val path = afterTs.substringAfter(' ', "").substringBefore('?').lowercase(Locale.US)

        val kind = when {
            path.isBlank() -> "other"
            path.startsWith("/gui/touch") || path.startsWith("/gui/swipe") ||
                path.startsWith("/gui/tap") || path.startsWith("/gui/click") -> "click"
            path.startsWith("/gui/set-text") || path.startsWith("/ui/set-text") ||
                path.startsWith("/ui/click") -> "type"
            path.startsWith("/gui/") -> "click"
            path.startsWith("/ui/") -> "window"
            path.startsWith("/shot") || path.startsWith("/screenshot") ||
                path.startsWith("/capture/") -> "screenshot"
            path.startsWith("/files/") -> "files"
            path.startsWith("/run") || path.startsWith("/jobs/") -> "command"
            path.startsWith("/apps/") || path.startsWith("/open") -> "browser"
            path.startsWith("/clipboard") -> "clipboard"
            path.startsWith("/notifications") -> "other"
            else -> "other"
        }

        // A 4xx/5xx in the audit line means that request failed.
        val failed = Regex("\\u0020(4\\d{2}|5\\d{2})\\b").containsMatchIn(body) ||
            body.contains("ERROR", ignoreCase = true) ||
            body.contains("DENIED", ignoreCase = true)

        val millis = parseClockToMillis(line.trim().take(8))

        return MahiruState.Event(
            id = idx,
            ts = millis,
            kind = if (failed) "error" else kind,
            text = afterTs.ifBlank { body },
            ok = !failed,
            status = if (failed) 500 else null,
        )
    }

    /** Today's HH:mm:ss -> epoch millis, so the 25 s sleepy window works. */
    private fun parseClockToMillis(hhmmss: String): Long = try {
        val d: Date = clock.parse(hhmmss) ?: Date()
        val now = Date()
        val calToday = java.util.Calendar.getInstance().apply {
            time = d
            val t = java.util.Calendar.getInstance().apply { time = now }
            set(java.util.Calendar.YEAR, t.get(java.util.Calendar.YEAR))
            set(java.util.Calendar.MONTH, t.get(java.util.Calendar.MONTH))
            set(java.util.Calendar.DAY_OF_MONTH, t.get(java.util.Calendar.DAY_OF_MONTH))
        }
        calToday.timeInMillis
    } catch (_: Exception) { System.currentTimeMillis() }

    private fun getJson(path: String): JSONObject? = try {
        JSONObject(get(path))
    } catch (_: Exception) {
        null
    }

    private fun get(path: String): String {
        val conn = (URL(path).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 4_000
            readTimeout = 4_000
            setRequestProperty("X-Bridge-Token", token)
        }
        try {
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}
