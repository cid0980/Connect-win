package com.cid0980.connectwin

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.os.Bundle
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import com.cid0980.connectwin.realtime.LatencyStats
import com.cid0980.connectwin.realtime.ScreenCaptureService

class BridgeAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: BridgeAccessibilityService? = null
            private set

        @Volatile
        var currentPackage: String = ""
            private set

        @Volatile
        var currentActivity: String = ""
            private set

        /**
         * elapsedRealtime of the last accessibility event (window/content/focus
         * change). Lets ui/wait react to a change instead of polling, and lets fast
         * capture tell "screen is static" apart from "capture has stalled".
         */
        @Volatile
        var lastUiEventAtMs: Long = 0L
            private set

        @Volatile
        private var uiEventSeq: Long = 0L
        private val uiEventLock = java.util.concurrent.locks.ReentrantLock()
        private val uiEventCond = uiEventLock.newCondition()

        /** Accessibility takeScreenshot refuses calls closer than ~333 ms apart. */
        private const val SHOT_MIN_INTERVAL_MS = 340L
        /** A slow-path shot younger than this is reused if nothing changed since. */
        private const val SHOT_REUSE_MS = 333L
    }

    private val shotExecutor = Executors.newSingleThreadExecutor()
    private val arenaMonitor by lazy { ArenaCompletionMonitor(this) }
    private val touch by lazy { com.cid0980.connectwin.realtime.ContinuousTouchEngine(this) }

    // Continuous, human-like multi-touch (held fingers, coalesced moves).
    fun touchDown(pointer: Int, x: Int, y: Int) = touch.down(pointer, x, y)
    fun touchMove(pointer: Int, x: Int, y: Int) = touch.move(pointer, x, y)
    fun touchUp(pointer: Int) = touch.up(pointer)
    fun touchPress(pointer: Int, x: Int, y: Int, holdMs: Long) = touch.press(pointer, x, y, holdMs)
    fun touchCancelAll() = touch.cancelAll()
    fun touchState(): JSONObject = touch.stateJson()
    fun setTouchTickMs(ms: Long) = touch.setTickMs(ms)

    data class ParsedNode(
        val ref: Int,
        val text: String,
        val desc: String,
        val id: String,
        val fullId: String,
        val cls: String,
        val pkg: String,
        val clickable: Boolean,
        val longClickable: Boolean,
        val editable: Boolean,
        val scrollable: Boolean,
        val checkable: Boolean,
        val checked: Boolean,
        val focused: Boolean,
        val enabled: Boolean,
        val bounds: Rect,
        val rawNode: AccessibilityNodeInfo
    ) {
        val cx: Int get() = bounds.centerX()
        val cy: Int get() = bounds.centerY()

        fun toJson(): JSONObject = JSONObject().apply {
            put("ref", ref)
            put("text", text)
            put("desc", desc)
            put("id", id)
            put("class", cls)
            put("pkg", pkg)
            put("clickable", clickable)
            put("editable", editable)
            put("scrollable", scrollable)
            if (checkable) put("checked", checked)
            if (focused) put("focused", true)
            put("bounds", JSONArray(listOf(bounds.left, bounds.top, bounds.right, bounds.bottom)))
            put("center", JSONArray(listOf(cx, cy)))
        }
    }

    @Volatile
    private var lastNodes: List<ParsedNode> = emptyList()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        BridgeState.log("AccessibilityService connected")
        monitorEnabled(!BridgeState.stoppedAll(this))
    }

    fun monitorEnabled(enabled: Boolean) {
        if (enabled) arenaMonitor.start() else arenaMonitor.stop()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || BridgeState.stoppedAll(this)) return
        lastUiEventAtMs = android.os.SystemClock.elapsedRealtime()
        invalidateShotCache()
        uiEventLock.lock()
        try {
            uiEventSeq++
            uiEventCond.signalAll()
        } finally {
            uiEventLock.unlock()
        }
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString() ?: ""
            val cls = event.className?.toString() ?: ""
            if (pkg.isNotBlank() && pkg != "com.android.systemui") {
                currentPackage = pkg
                if (cls.isNotBlank()) currentActivity = cls
            } else if (pkg.isNotBlank() && currentPackage.isBlank()) {
                currentPackage = pkg
            }
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        arenaMonitor.stop()
        runCatching { touch.shutdown() }
        if (instance === this) instance = null
        BridgeState.log("AccessibilityService disconnected")
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    fun screenSize(): Pair<Int, Int> {
        // Accessibility bounds and screenshots are in physical display coordinates,
        // including system bars, rather than the application window's metrics.
        val point = Point()
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        wm.defaultDisplay.getRealSize(point)
        return Pair(point.x, point.y)
    }

    // ==================================================================
    // UI DOM SNAPSHOT & ELEMENT RESOLUTION
    // ==================================================================
    fun collectNodes(includeAll: Boolean = false): List<ParsedNode> {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        runCatching {
            val winList = windows
            if (!winList.isNullOrEmpty()) {
                // Sort active/application windows first, system overlays included
                val sorted = winList.sortedWith(
                    compareByDescending<AccessibilityWindowInfo> { it.isActive }
                        .thenByDescending { it.isFocused }
                        .thenByDescending { it.layer }
                )
                for (w in sorted) {
                    w.root?.let { root ->
                        runCatching { root.refresh() }
                        roots.add(root)
                    }
                }
            }
        }
        if (roots.isEmpty()) {
            rootInActiveWindow?.let { roots.add(it) }
        }

        val out = mutableListOf<ParsedNode>()
        var nextRef = 1
        val (sw, sh) = screenSize()

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 60) return
            if (node.isVisibleToUser) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val validBounds = rect.width() > 2 && rect.height() > 2 &&
                    rect.right > 0 && rect.bottom > 0 && rect.left < sw && rect.top < sh
                if (validBounds) {
                    val text = node.text?.toString()?.trim() ?: ""
                    val desc = node.contentDescription?.toString()?.trim() ?: ""
                    val fullId = node.viewIdResourceName ?: ""
                    val shortId = fullId.substringAfterLast("/", fullId)
                    val clsName = node.className?.toString()?.substringAfterLast(".") ?: ""
                    val editable = node.isEditable || clsName.contains("EditText", ignoreCase = true)
                    val interesting = text.isNotEmpty() || desc.isNotEmpty() ||
                        node.isClickable || editable || node.isScrollable || node.isCheckable ||
                        (includeAll && shortId.isNotEmpty())
                    if (interesting) {
                        out.add(
                            ParsedNode(
                                ref = nextRef++,
                                text = text,
                                desc = desc,
                                id = shortId,
                                fullId = fullId,
                                cls = clsName,
                                pkg = node.packageName?.toString() ?: "",
                                clickable = node.isClickable,
                                longClickable = node.isLongClickable,
                                editable = editable,
                                scrollable = node.isScrollable,
                                checkable = node.isCheckable,
                                checked = node.isChecked,
                                focused = node.isFocused,
                                enabled = node.isEnabled,
                                bounds = rect,
                                rawNode = node
                            )
                        )
                    }
                }
            }
            val count = node.childCount
            for (i in 0 until count) {
                walk(node.getChild(i), depth + 1)
            }
        }

        for (r in roots) {
            walk(r, 0)
        }
        lastNodes = out
        return out
    }

    fun uiStateJson(full: Boolean = false): JSONObject {
        val nodes = collectNodes(false)
        val (w, h) = screenSize()
        val fgPkg = nodes.firstOrNull { it.pkg.isNotBlank() && it.pkg != "com.android.systemui" }?.pkg
            ?: currentPackage

        val texts = JSONArray()
        val buttons = JSONArray()
        val inputs = JSONArray()
        val seenBtn = HashSet<String>()
        val seenTxt = HashSet<String>()

        for (n in nodes) {
            val label = when {
                n.text.isNotEmpty() -> n.text
                n.desc.isNotEmpty() -> n.desc
                else -> n.id
            }.take(if (full) 4096 else 90)

            if (n.editable) {
                inputs.put(JSONObject().apply {
                    put("ref", n.ref)
                    put("label", label)
                    put("id", n.id)
                    put("focused", n.focused)
                    put("center", JSONArray(listOf(n.cx, n.cy)))
                })
            } else if (n.clickable) {
                val dedupKey = "$label@${n.cx / 24},${n.cy / 24}"
                if (label.isNotEmpty() && seenBtn.add(dedupKey) && buttons.length() < (if (full) 150 else 45)) {
                    buttons.put(JSONObject().apply {
                        put("ref", n.ref)
                        put("label", label)
                        if (n.id.isNotEmpty()) put("id", n.id)
                        put("center", JSONArray(listOf(n.cx, n.cy)))
                    })
                }
            } else if (n.text.isNotEmpty() && seenTxt.add(label) && texts.length() < (if (full) 150 else 40)) {
                texts.put(label)
            }
        }

        return JSONObject().apply {
            put("foreground_package", fgPkg)
            put("foreground_activity", currentActivity)
            put("screen", JSONArray(listOf(w, h)))
            put("coordinate_space", "physical_display_pixels")
            put("total_nodes", nodes.size)
            put("texts", texts)
            put("buttons", buttons)
            put("inputs", inputs)
        }
    }

    fun uiTreeJson(includeAll: Boolean = false): JSONObject {
        val nodes = collectNodes(includeAll)
        val (w, h) = screenSize()
        val arr = JSONArray()
        nodes.forEach { arr.put(it.toJson()) }
        return JSONObject().apply {
            put("screen", JSONArray(listOf(w, h)))
            put("count", nodes.size)
            put("nodes", arr)
        }
    }

    private fun matchNode(
        ref: Int? = null,
        text: String? = null,
        desc: String? = null,
        resId: String? = null,
        exact: Boolean = false,
        index: Int = 0,
        preferEditable: Boolean = false
    ): List<ParsedNode> {
        if (ref != null) {
            // Re-identify a snapshot reference against fresh nodes; never silently
            // apply an old numeric ref to a different node after a screen change.
            val previous = lastNodes.firstOrNull { it.ref == ref } ?: return emptyList()
            val freshNodes = collectNodes(true)
            return freshNodes.filter { n ->
                n.pkg == previous.pkg && n.cls == previous.cls && n.id == previous.id &&
                    n.text == previous.text && n.desc == previous.desc &&
                    kotlin.math.abs(n.cx - previous.cx) <= 8 && kotlin.math.abs(n.cy - previous.cy) <= 8
            }.takeIf { it.size == 1 } ?: emptyList()
        }

        fun matchesStr(actual: String, query: String): Boolean {
            if (actual.isEmpty()) return false
            return if (exact) actual.equals(query, ignoreCase = true)
            else actual.contains(query, ignoreCase = true)
        }

        val fresh = collectNodes(true)
        val filtered = fresh.filter { n ->
            val okText = text.isNullOrEmpty() || matchesStr(n.text, text) || matchesStr(n.desc, text)
            val okDesc = desc.isNullOrEmpty() || matchesStr(n.desc, desc)
            val okId = resId.isNullOrEmpty() || matchesStr(n.id, resId) || matchesStr(n.fullId, resId)
            okText && okDesc && okId
        }
        if (preferEditable) {
            val eds = filtered.filter { it.editable }
            if (eds.isNotEmpty()) return eds
        }
        val clickables = filtered.filter { it.clickable }
        return if (clickables.isNotEmpty() && !preferEditable) clickables + (filtered - clickables.toSet())
        else filtered
    }

    private fun performClickableNodeOrParent(node: AccessibilityNodeInfo, longClick: Boolean): Boolean {
        val action = if (longClick) AccessibilityNodeInfo.ACTION_LONG_CLICK
        else AccessibilityNodeInfo.ACTION_CLICK

        var cur: AccessibilityNodeInfo? = node
        var hops = 0
        while (cur != null && hops < 6) {
            val canAct = if (longClick) cur.isLongClickable else cur.isClickable
            if (canAct) com.cid0980.connectwin.overlay.CompanionSignals.gate.gesture(
                android.os.SystemClock.elapsedRealtime(), if (longClick) 600L else 0L
            )
            if (canAct && cur.performAction(action)) {
                return true
            }
            cur = cur.parent
            hops++
        }
        return false
    }

    fun uiClick(
        ref: Int? = null,
        text: String? = null,
        desc: String? = null,
        resId: String? = null,
        exact: Boolean = false,
        index: Int = 0,
        longClick: Boolean = false,
        method: String = "auto",
        expectText: String? = null,
        expectTimeoutMs: Long = 3000L
    ): JSONObject {
        invalidateShotCache()
        require(method == "auto" || method == "gesture" || method == "accessibility") { "Unknown click method" }
        val matches = matchNode(ref = ref, text = text, desc = desc, resId = resId, exact = exact)
        if (matches.isEmpty()) {
            val visible = JSONArray()
            lastNodes.mapNotNull {
                it.text.ifEmpty { it.desc }.ifEmpty { null }
            }.distinct().take(25).forEach { visible.put(it) }
            return JSONObject().apply {
                put("ok", false)
                put("error", if (ref != null) "stale_or_ambiguous_ref" else "not_found")
                put("visible_labels", visible)
            }
        }
        val chosen = matches[index.coerceIn(0, matches.size - 1)]
        val viaAction = method != "gesture" && performClickableNodeOrParent(chosen.rawNode, longClick)
        val viaGesture = if (!viaAction && method != "accessibility") {
            if (longClick) longPress(chosen.cx, chosen.cy, 550) else tap(chosen.cx, chosen.cy, 55)
        } else false
        val accepted = viaAction || viaGesture
        val verification = if (accepted && !expectText.isNullOrBlank()) {
            uiWait(text = expectText, timeoutMs = expectTimeoutMs)
        } else null

        return JSONObject().apply {
            put("ok", accepted && (verification?.optBoolean("ok") ?: true))
            put("accepted", accepted)
            put("verified", verification?.optBoolean("ok") ?: false)
            put("verification_requested", verification != null)
            if (verification != null) put("verification", verification)
            put("method", if (viaAction) "accessibility_action" else if (viaGesture) "gesture_tap" else "none")
            put("clicked_center", JSONArray(listOf(chosen.cx, chosen.cy)))
            put("matched", chosen.toJson())
        }
    }

    fun uiSetText(
        value: String,
        ref: Int? = null,
        target: String? = null,
        resId: String? = null,
        append: Boolean = false,
        submit: Boolean = false
    ): JSONObject {
        invalidateShotCache()
        var chosen: ParsedNode? = null
        if (ref != null || !target.isNullOrEmpty() || !resId.isNullOrEmpty()) {
            val matches = matchNode(ref = ref, text = target, resId = resId, preferEditable = true)
            chosen = matches.firstOrNull { it.editable }
            if (chosen == null) {
                return JSONObject().put("ok", false).put("error", if (ref != null) "stale_or_ambiguous_ref" else "target_not_found")
            }
        }
        if (chosen == null) {
            val all = collectNodes(true)
            chosen = all.firstOrNull { it.editable && it.focused }
                ?: all.firstOrNull { it.editable }
        }

        if (chosen == null) {
            return JSONObject().apply {
                put("ok", false)
                put("error", "no_editable_node_found")
            }
        }

        val raw = chosen.rawNode
        com.cid0980.connectwin.overlay.CompanionSignals.gate.gesture(android.os.SystemClock.elapsedRealtime(), 100L)
        if (!raw.isFocused) {
            raw.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            raw.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }

        val finalText = if (append && chosen.text.isNotEmpty()) chosen.text + value else value
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalText)
        }
        val setOk = raw.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)

        var submitted = false
        if (submit) {
            Thread.sleep(80)
            submitted = raw.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }

        return JSONObject().apply {
            put("ok", setOk)
            put("length", finalText.length)
            put("submitted", submitted)
            put("target", chosen.toJson())
        }
    }

    fun uiWait(
        text: String? = null,
        desc: String? = null,
        resId: String? = null,
        gone: Boolean = false,
        timeoutMs: Long = 6000L,
        includeState: Boolean = true
    ): JSONObject {
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(200L, 25_000L)
        val t0 = System.currentTimeMillis()
        var checks = 0
        while (true) {
            // Read the event counter BEFORE checking, so a change that lands while
            // we check is not missed by the wait below.
            val seqBefore = uiEventSeq
            val matches = matchNode(text = text, desc = desc, resId = resId)
            checks++
            val satisfied = if (gone) matches.isEmpty() else matches.isNotEmpty()
            if (satisfied) {
                return JSONObject().apply {
                    put("ok", true)
                    put("waited_ms", System.currentTimeMillis() - t0)
                    put("checks", checks)
                    if (!gone && matches.isNotEmpty()) {
                        put("matched", matches.first().toJson())
                    }
                    if (includeState) put("state", uiStateJson())
                }
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) break
            // Event-driven: wake as soon as the screen reports a change (events are
            // batched every ~50 ms by the service config) instead of a fixed 150 ms
            // sleep. The 250 ms cap is a safety net for screens that change without
            // emitting events.
            awaitUiEvent(seqBefore, minOf(remaining, 250L))
        }
        return JSONObject().apply {
            put("ok", false)
            put("timeout", true)
            put("waited_ms", System.currentTimeMillis() - t0)
            put("checks", checks)
            if (includeState) put("state", uiStateJson())
        }
    }

    private fun awaitUiEvent(seqBefore: Long, maxWaitMs: Long) {
        uiEventLock.lock()
        try {
            var nanos = TimeUnit.MILLISECONDS.toNanos(maxWaitMs)
            while (uiEventSeq == seqBefore && nanos > 0L) {
                nanos = uiEventCond.awaitNanos(nanos)
            }
        } catch (ie: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            uiEventLock.unlock()
        }
    }

    // ==================================================================
    // GESTURE ENGINE (TAP, LONG-PRESS, SWIPE, PINCH, GLOBAL ACTIONS)
    // ==================================================================
    /**
     * Dispatch a gesture and report whether the screen actually changed.
     *
     * This exists because `dispatchGesture` returning true only means Android accepted
     * the intent. A tap that lands on a loading overlay, a modal, or dead space returns
     * true and does nothing, which is the single most common cause of automation that
     * "works" but ends up somewhere unintended.
     *
     * @return effect: "changed" | "unchanged" | "unknown", plus latency_ms when a
     *         change was measured, or a reason describing why no verdict is possible.
     */
    fun dispatchAndVerify(
        gesture: GestureDescription,
        what: String,
        timeoutMs: Long = 8000L,
        waitMs: Long = 400L
    ): JSONObject {
        // dispatchGestureSync registers the measurement (it holds the baseline frame),
        // so here we only watch for that series growing. Registering a second one would
        // double-count every verified tap.
        val captureRunning = ScreenCaptureService.isRunning()
        val before = LatencyStats.report().inputLatency.count
        val dispatched = dispatchGestureSync(gesture, timeoutMs)
        val res = JSONObject()
        res.put("dispatched", dispatched)
        if (!dispatched) {
            res.put("effect", "unchanged")
            res.put("reason", "gesture_rejected")
            return res
        }
        if (!captureRunning) {
            res.put("effect", "unknown")
            res.put("reason", "fast_capture_off")
            res.put(
                "hint",
                "Start fast capture (MediaProjection) to verify input; " +
                    "accessibility screenshots are too slow to time."
            )
            return res
        }
        // Poll for a settled measurement rather than sleeping a fixed time.
        val deadline = android.os.SystemClock.elapsedRealtime() + waitMs
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val rep = LatencyStats.report()
            if (rep.inputLatency.count > before) {
                res.put("effect", "changed")
                res.put("latency_ms", rep.inputLatency.max)
                res.put("sample", what)
                return res
            }
            try {
                Thread.sleep(15L)
            } catch (ie: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        // No frame registered a change. Only claim "unchanged" if we actually had
        // frames to look at; otherwise we cannot distinguish "nothing happened"
        // from "capture is stalled".
        val rep = LatencyStats.report()
        val age = ScreenCaptureService.frameStore.ageMs()
        if (age in 0L..1500L) {
            res.put("effect", "unchanged")
            res.put("reason", "no_pixel_change")
        } else {
            res.put("effect", "unknown")
            res.put("reason", "stale_or_no_frames")
            res.put("frame_age_ms", ScreenCaptureService.frameStore.ageMs())
        }
        return res
    }

    private fun dispatchGestureSync(gesture: GestureDescription, timeoutMs: Long = 8000L): Boolean {
        val latch = CountDownLatch(1)
        var completed = false
        // Register an input-latency measurement before the gesture goes out so the
        // very next changed frame resolves it. Only when fast capture is live: the
        // accessibility screenshot path is far too slow to time an input.
        if (ScreenCaptureService.isRunning()) {
            ScreenCaptureService.frameStore.use { bmp ->
                LatencyStats.onDispatch(
                    "gesture",
                    LatencyStats.signature(bmp),
                    bmp.width,
                    bmp.height,
                    android.os.SystemClock.elapsedRealtime()
                )
            }
        }
        invalidateShotCache()
        if (CallPause.blocked) return false
        val strokes = (0 until gesture.strokeCount).map { gesture.getStroke(it) }
        com.cid0980.connectwin.overlay.CompanionSignals.gate.dispatch(
            android.os.SystemClock.elapsedRealtime(),
            strokes.maxOfOrNull { it.startTime + it.duration } ?: 0L,
            strokes.map { it.startTime }
        )
        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    completed = true
                    latch.countDown()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    completed = false
                    latch.countDown()
                }
            },
            null
        )
        if (!dispatched) {
            LatencyStats.cancelDispatch()
            return false
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return completed
    }

    // One bounded Android gesture can include overlapping taps and swipes.
    fun timedGesture(strokes: org.json.JSONArray): Boolean {
        require(strokes.length() in 1..10) { "Provide 1 to 10 strokes" }
        val builder = GestureDescription.Builder()
        for (i in 0 until strokes.length()) {
            val s = strokes.getJSONObject(i)
            val start = s.optLong("start_ms", 0)
            val duration = s.optLong("duration_ms", 60)
            require(start in 0..9950 && duration in 20..5000 && start + duration <= 10000) {
                "Stroke timing must fit within 10 seconds"
            }
            val x = s.getInt("x")
            val y = s.getInt("y")
            val path = Path().apply {
                moveTo(x.toFloat(), y.toFloat())
                if (s.has("x2") && s.has("y2")) lineTo(s.getInt("x2").toFloat(), s.getInt("y2").toFloat())
            }
            builder.addStroke(GestureDescription.StrokeDescription(path, start, duration))
        }
        return dispatchGestureSync(builder.build(), 12000L)
    }

    fun tap(x: Int, y: Int, durationMs: Long = 55L): Boolean {
        val p = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(p, 0L, durationMs.coerceIn(20L, 2000L))
        return dispatchGestureSync(GestureDescription.Builder().addStroke(stroke).build())
    }

    /**
     * Press at the first point, drag through every waypoint, release — one gesture,
     * one dispatch. For game/camera control this replaces N individual swipes and
     * avoids the finger lifting between segments (which cancels pan/drag in most
     * engines and makes virtual joysticks snap back to centre).
     *
     * @param points flattened [x0,y0, x1,y1, ...], 2..40 waypoints, integer display px.
     */
    fun dragPath(points: IntArray, durationMs: Long = 500L): Boolean {
        require(points.size >= 4 && points.size % 2 == 0) {
            "dragPath needs at least 2 [x,y] points"
        }
        require(points.size / 2 <= 40) { "Maximum 40 waypoints" }
        val path = Path().apply {
            moveTo(points[0].toFloat(), points[1].toFloat())
            var i = 2
            while (i < points.size) {
                lineTo(points[i].toFloat(), points[i + 1].toFloat())
                i += 2
            }
        }
        val stroke = GestureDescription.StrokeDescription(
            path, 0L, durationMs.coerceIn(50L, 10_000L)
        )
        return dispatchGestureSync(GestureDescription.Builder().addStroke(stroke).build(), 12_000L)
    }

    fun longPress(x: Int, y: Int, durationMs: Long = 550L): Boolean =
        tap(x, y, durationMs.coerceIn(350L, 5000L))

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 280L): Boolean {
        val p = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        val stroke = GestureDescription.StrokeDescription(p, 0L, durationMs.coerceIn(40L, 8000L))
        return dispatchGestureSync(GestureDescription.Builder().addStroke(stroke).build())
    }

    fun pinch(cx: Int, cy: Int, startSpan: Int, endSpan: Int, durationMs: Long = 350L): Boolean {
        val half1 = (startSpan / 2).coerceAtLeast(10)
        val half2 = (endSpan / 2).coerceAtLeast(10)
        val p1 = Path().apply {
            moveTo((cx - half1).toFloat(), cy.toFloat())
            lineTo((cx - half2).toFloat(), cy.toFloat())
        }
        val p2 = Path().apply {
            moveTo((cx + half1).toFloat(), cy.toFloat())
            lineTo((cx + half2).toFloat(), cy.toFloat())
        }
        val dur = durationMs.coerceIn(100L, 4000L)
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p1, 0L, dur))
            .addStroke(GestureDescription.StrokeDescription(p2, 0L, dur))
            .build()
        return dispatchGestureSync(g)
    }

    fun scrollScreen(dy: Int = -2): JSONObject {
        val (w, h) = screenSize()
        val cx = w / 2
        val (y1, y2) = if (dy < 0) {
            // Scroll down page -> finger swipes up
            Pair((h * 0.73).toInt(), (h * 0.27).toInt())
        } else {
            // Scroll up page -> finger swipes down
            Pair((h * 0.27).toInt(), (h * 0.73).toInt())
        }
        val steps = kotlin.math.abs(dy).coerceIn(1, 6)
        var ok = true
        repeat(steps) { idx ->
            ok = swipe(cx, y1, cx, y2, 260L) && ok
            if (idx + 1 < steps) Thread.sleep(140)
        }
        return JSONObject().apply {
            put("ok", ok)
            put("scrolled", dy)
            put("from_y", y1)
            put("to_y", y2)
        }
    }

    fun triggerGlobalAction(name: String): Boolean {
        invalidateShotCache()
        val act = when (name.trim().lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents", "app_switch", "overview" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "power_dialog", "power" -> GLOBAL_ACTION_POWER_DIALOG
            "lock_screen", "lock", "sleep" -> GLOBAL_ACTION_LOCK_SCREEN
            "split_screen" -> GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN
            "take_screenshot" -> GLOBAL_ACTION_TAKE_SCREENSHOT
            "dismiss_shade" -> if (android.os.Build.VERSION.SDK_INT >= 31) 15 else GLOBAL_ACTION_BACK
            else -> return false
        }
        return performGlobalAction(act)
    }

    // ==================================================================
    // SCREENSHOT (ANDROID 11+ ZERO-POPUP + CROP / DOWNSCALE / JPEG)
    // ==================================================================
    data class CapturedShot(
        val bytes: ByteArray,
        val mime: String,
        val origWidth: Int,
        val origHeight: Int,
        val outWidth: Int,
        val outHeight: Int
    )

    // ------------------------------------------------------------------
    // Slow-path (accessibility) screenshot acquisition.
    //
    // Android refuses takeScreenshot calls closer than ~333 ms apart. The old code
    // retried with fixed 380/760/1140 ms sleeps, so two quick shots could cost over
    // a second. Now:
    //  - a shot younger than 333 ms is reused, but ONLY if no gesture, UI action or
    //    accessibility event happened since (any of those invalidates it), so a
    //    "tap then shot" never returns the pre-tap screen;
    //  - otherwise we wait exactly the remaining cool-down, not a fixed backoff.
    // ------------------------------------------------------------------
    private val shotCacheLock = Any()      // short holds only; taken from the main thread
    private val shotAcquireLock = Any()    // serialises takeScreenshot calls
    private var cachedShot: Bitmap? = null
    private var cachedShotAt = 0L
    @Volatile private var shotGeneration = 0L
    private var lastShotRequestAt = 0L

    fun invalidateShotCache() {
        synchronized(shotCacheLock) {
            shotGeneration++
            cachedShot?.let { if (!it.isRecycled) it.recycle() }
            cachedShot = null
        }
    }

    private fun cachedShotCopy(): Bitmap? = synchronized(shotCacheLock) {
        val c = cachedShot
        if (c != null && !c.isRecycled &&
            android.os.SystemClock.elapsedRealtime() - cachedShotAt < SHOT_REUSE_MS
        ) c.copy(Bitmap.Config.ARGB_8888, false) else null
    }

    /** Returns a private bitmap the caller owns (and must recycle). */
    private fun acquireScreenshot(fresh: Boolean): Bitmap {
        if (!fresh) cachedShotCopy()?.let { return it }
        synchronized(shotAcquireLock) {
            // Another caller may have just taken one while we waited for the lock.
            if (!fresh) cachedShotCopy()?.let { return it }
            val genAtStart = shotGeneration
            var bitmap: Bitmap? = null
            var lastError = -1
            for (attempt in 1..4) {
                val wait = lastShotRequestAt + SHOT_MIN_INTERVAL_MS - android.os.SystemClock.elapsedRealtime()
                if (wait > 0) Thread.sleep(wait)
                lastShotRequestAt = android.os.SystemClock.elapsedRealtime()

                val latch = CountDownLatch(1)
                val bmpRef = AtomicReference<Bitmap?>(null)
                var errCode = 0
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    shotExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            try {
                                val hb = screenshot.hardwareBuffer
                                val wrapped = Bitmap.wrapHardwareBuffer(hb, screenshot.colorSpace)
                                val soft = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                                wrapped?.recycle()
                                hb.close()
                                bmpRef.set(soft)
                            } catch (_: Throwable) {
                                errCode = -99
                            } finally {
                                latch.countDown()
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            errCode = errorCode
                            latch.countDown()
                        }
                    }
                )
                latch.await(6, TimeUnit.SECONDS)
                bitmap = bmpRef.get()
                if (bitmap != null) break
                lastError = errCode
                // Only the cool-down error is worth retrying; the loop head waits
                // exactly as long as the cool-down still needs.
                if (errCode != ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) break
            }

            val shot = bitmap ?: throw IllegalStateException(
                "takeScreenshot failed (errorCode=$lastError). Note: FLAG_SECURE screens block capture."
            )
            synchronized(shotCacheLock) {
                // Cache only if nothing changed while the shot was in flight.
                if (shotGeneration == genAtStart) {
                    cachedShot?.let { if (!it.isRecycled) it.recycle() }
                    cachedShot = shot.copy(Bitmap.Config.ARGB_8888, false)
                    cachedShotAt = android.os.SystemClock.elapsedRealtime()
                }
            }
            return shot
        }
    }

    fun captureScreenshot(
        region: String? = null,
        maxWidth: Int? = null,
        format: String = "jpg",
        quality: Int = 75,
        fresh: Boolean = false
    ): CapturedShot {
        val src = acquireScreenshot(fresh)
        val origW = src.width
        val origH = src.height
        var working = src

        try {
            if (!region.isNullOrBlank()) {
                val parts = region.split(",").map { it.trim().toInt() }
                if (parts.size == 4) {
                    val x = parts[0].coerceIn(0, origW - 1)
                    val y = parts[1].coerceIn(0, origH - 1)
                    val w = parts[2].coerceIn(1, origW - x)
                    val h = parts[3].coerceIn(1, origH - y)
                    val cropped = Bitmap.createBitmap(working, x, y, w, h)
                    if (cropped !== working) {
                        working.recycle()
                        working = cropped
                    }
                }
            }

            if (maxWidth != null && maxWidth > 32 && working.width > maxWidth) {
                val ratio = maxWidth.toFloat() / working.width.toFloat()
                val targetH = (working.height * ratio).toInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(working, maxWidth, targetH, true)
                if (scaled !== working) {
                    working.recycle()
                    working = scaled
                }
            }

            val outW = working.width
            val outH = working.height
            val out = ByteArrayOutputStream()
            val isJpg = format.lowercase() in listOf("jpg", "jpeg")
            if (isJpg) {
                working.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(10, 95), out)
            } else {
                working.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            val mime = if (isJpg) "image/jpeg" else "image/png"
            return CapturedShot(out.toByteArray(), mime, origW, origH, outW, outH)
        } finally {
            if (!working.isRecycled) working.recycle()
        }
    }
}
