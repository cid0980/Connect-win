package com.cid0980.connectwin

import android.content.Context
import com.cid0980.connectwin.overlay.CompanionSignals
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.util.Base64
import com.cid0980.connectwin.realtime.BinaryProtocol
import com.cid0980.connectwin.realtime.FrameMath
import com.cid0980.connectwin.realtime.ReflexEngine
import com.cid0980.connectwin.realtime.ScreenCaptureService
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream

class BridgeHttpServer(
    private val context: Context,
    port: Int = BridgeState.HTTP_PORT
) : NanoWSD("127.0.0.1", port) {

    // ------------------------------------------------------------------
    // Transport tuning.
    //
    // TCP no-delay: every response leaves as headers + body (and every WebSocket
    // frame as one write). With Nagle on, the second segment can wait for the
    // peer's delayed ACK, which costs up to ~40 ms per message even on loopback.
    //
    // WebSocket keepalive: NanoHTTPD gives every socket the server's 30 s read
    // timeout, so a WebSocket the agent did not write to for 30 s was closed (and
    // its held fingers released) even though the agent was still connected. A
    // server ping every 10 s makes the client answer with a pong, which counts as
    // a read and keeps the socket open. Auth is unchanged: only sockets that
    // passed the token check are ever in [openSockets].
    // ------------------------------------------------------------------
    private val openSockets = java.util.concurrent.ConcurrentHashMap.newKeySet<WebSocket>()
    private val pingExecutor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "cw-ws-ping").apply { isDaemon = true }
    }

    init {
        pingExecutor.scheduleWithFixedDelay({
            for (ws in openSockets) {
                if (!ws.isOpen) { openSockets.remove(ws); continue }
                runCatching { ws.ping(PING_PAYLOAD) }
            }
        }, WS_PING_INTERVAL_MS, WS_PING_INTERVAL_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    override fun createClientHandler(finalAccept: java.net.Socket, inputStream: java.io.InputStream): ClientHandler {
        runCatching { finalAccept.tcpNoDelay = true }
        return super.createClientHandler(finalAccept, inputStream)
    }

    override fun stop() {
        pingExecutor.shutdownNow()
        openSockets.clear()
        super.stop()
    }

    private companion object {
        const val WS_PING_INTERVAL_MS = 10_000L
        // Smaller default image: 540 px wide JPEG at q65 is roughly half the bytes of
        // the old 720 px / q72 default, which matters most on a 4G upload. Pass
        // max_width / quality to get more detail.
        const val DEFAULT_SHOT_WIDTH = 540
        const val DEFAULT_SHOT_QUALITY = 65
        val PING_PAYLOAD = byteArrayOf(0x63, 0x77) // "cw"
    }

    private val authenticated = ThreadLocal<Boolean>()
    private fun jsonResp(status: Response.IStatus, obj: JSONObject): Response {
        if (authenticated.get() == true) obj.put("attention",LiveChat.attention())
        return newFixedLengthResponse(status, "application/json; charset=utf-8", obj.toString())
    }
    private fun notice(r: Response): Response = r.apply {
        addHeader("X-Chat-Unread", LiveChat.pending.toString())
        addHeader("X-Automation-State", LiveChat.state())
        addHeader("Cache-Control", "no-store")
    }

    private fun ok(obj: JSONObject): Response = jsonResp(Response.Status.OK, obj)

    private fun err(status: Response.IStatus, msg: String): Response =
        jsonResp(status, JSONObject().put("ok", false).put("error", msg).put("detail", msg))

    private fun q(session: IHTTPSession, key: String): String? =
        session.parameters[key]?.firstOrNull()

    private fun readBodyFiles(session: IHTTPSession): Map<String, String> {
        val files = HashMap<String, String>()
        if (session.method == Method.POST || session.method == Method.PUT || session.method == Method.PATCH) {
            runCatching { session.parseBody(files) }
        }
        return files
    }

    private fun readJson(session: IHTTPSession, preParsed: Map<String, String>? = null): JSONObject {
        val map = preParsed ?: readBodyFiles(session)
        val raw = map["postData"]?.trim() ?: ""
        if (raw.isEmpty()) return JSONObject()
        return runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
    }

    private fun requireA11y(): BridgeAccessibilityService =
        BridgeAccessibilityService.instance
            ?: throw IllegalStateException("AccessibilityService not enabled. Enable Connect-win in Settings -> Accessibility.")

    private fun requireNotifs(): BridgeNotificationService =
        BridgeNotificationService.instance
            ?: throw IllegalStateException("NotificationListener not enabled. Grant Notification Access in Connect-win.")

    // ------------------------------------------------------------------
    // Fast frame acquisition: prefer the MediaProjection frame store (no rate
    // limit) and fall back to the accessibility screenshot when capture is off.
    // ------------------------------------------------------------------
    private data class FrameResult(
        val bytes: ByteArray, val w: Int, val h: Int,
        val origW: Int, val origH: Int, val seq: Long, val source: String,
        val mime: String = "image/jpeg",
        /** Physical-pixel region the image covers, or null for the full screen. */
        val region: IntArray? = null,
        val key: String = ""
    )

    private fun physicalScreen(): Pair<Int, Int> =
        BridgeAccessibilityService.instance?.screenSize() ?: Pair(0, 0)

    // Shared single-entry encode cache: when a stream and an on-demand shot (or two
    // consumers) want the same frame at the same size/quality, encode once and reuse.
    private val frameCacheLock = Any()
    private var cachedFrameKey: String? = null
    private var cachedFrame: FrameResult? = null

    /** Seq of the frame the fast path would serve right now, or -1 for the slow path. */
    private fun currentFrameSeq(): Long =
        if (ScreenCaptureService.isRunning() && ScreenCaptureService.frameStore.seq > 0)
            ScreenCaptureService.frameStore.seq else -1L

    private fun frameKey(maxWidth: Int, quality: Int, region: IntArray?, png: Boolean): String =
        "$maxWidth:${quality.coerceIn(10, 95)}:${region?.joinToString("_") ?: "full"}:${if (png) "png" else "jpg"}"

    /**
     * Encode the current screen.
     *
     * Fast path (MediaProjection running): crop/scale/encode straight from the live
     * frame, ~20-40 ms on-device. Regions and PNG used to force the accessibility
     * screenshot, which Android limits to one every ~333 ms; now they take the fast
     * path too. Falls back to the accessibility screenshot only when fast capture is
     * off. [region] is "x,y,w,h" in physical pixels on both paths.
     */
    private fun grabFrame(
        maxWidth: Int,
        quality: Int,
        region: String? = null,
        format: String = "jpg",
        fresh: Boolean = false
    ): FrameResult {
        val png = format.lowercase() == "png"
        val reg = FrameMath.parseRegion(region)
        if (!region.isNullOrBlank() && reg == null) {
            throw IllegalArgumentException("region must be x,y,w,h in physical pixels")
        }
        val q = quality.coerceIn(10, 95)
        if (ScreenCaptureService.isRunning()) {
            val seq = ScreenCaptureService.frameStore.seq
            val key = frameKey(maxWidth, q, reg, png)
            val cacheKey = "$seq:$key"
            synchronized(frameCacheLock) {
                if (cachedFrameKey == cacheKey) cachedFrame?.let { return it }
            }
            val bmp = ScreenCaptureService.frameStore.copy()
            if (bmp != null) {
                try {
                    val (pw, ph) = physicalScreen()
                    val origW = if (pw > 0) pw else bmp.width
                    val origH = if (ph > 0) ph else bmp.height
                    var work = bmp
                    var physRegion: IntArray? = null
                    if (reg != null) {
                        val m = FrameMath.mapRegion(reg, origW, origH, bmp.width, bmp.height)
                        physRegion = FrameMath.clampRegion(reg, origW, origH)
                        work = Bitmap.createBitmap(bmp, m[0], m[1], m[2], m[3])
                    }
                    if (maxWidth in 1 until work.width) {
                        val ratio = maxWidth.toFloat() / work.width
                        val th = (work.height * ratio).toInt().coerceAtLeast(1)
                        val scaled = Bitmap.createScaledBitmap(work, maxWidth, th, true)
                        if (scaled !== work) {
                            if (work !== bmp) work.recycle()
                            work = scaled
                        }
                    }
                    val out = ByteArrayOutputStream()
                    if (png) work.compress(Bitmap.CompressFormat.PNG, 100, out)
                    else work.compress(Bitmap.CompressFormat.JPEG, q, out)
                    val res = FrameResult(
                        out.toByteArray(), work.width, work.height, origW, origH,
                        seq, "mediaprojection", if (png) "image/png" else "image/jpeg",
                        physRegion, key
                    )
                    if (work !== bmp) work.recycle()
                    synchronized(frameCacheLock) { cachedFrameKey = cacheKey; cachedFrame = res }
                    return res
                } finally {
                    if (!bmp.isRecycled) bmp.recycle()
                }
            }
        }
        val shot = requireA11y().captureScreenshot(
            region = if (reg != null) region else null,
            maxWidth = if (maxWidth > 0) maxWidth else null,
            format = if (png) "png" else "jpg",
            quality = q,
            fresh = fresh
        )
        return FrameResult(
            shot.bytes, shot.outWidth, shot.outHeight, shot.origWidth, shot.origHeight,
            -1L, "accessibility", shot.mime,
            reg?.let { FrameMath.clampRegion(it, shot.origWidth, shot.origHeight) }
        )
    }

    /** since_seq from the query string, the JSON body, or an X-Since-Seq header. */
    private fun sinceSeq(session: IHTTPSession, body: JSONObject? = null): Long? =
        body?.takeIf { it.has("since_seq") }?.optLong("since_seq")
            ?: q(session, "since_seq")?.toLongOrNull()
            ?: session.headers["x-since-seq"]?.toLongOrNull()

    /**
     * Skip-unchanged check, done BEFORE any encode: true when the caller already
     * holds the frame it would get (same seq, via since_seq or If-None-Match).
     */
    private fun callerHasFrame(session: IHTTPSession, since: Long?, key: String): Boolean {
        val seq = currentFrameSeq()
        if (seq < 0) return false
        return FrameMath.isUnchanged(since, seq) ||
            FrameMath.matchesEtag(session.headers["if-none-match"], seq, key)
    }

    private fun addFrameHeaders(resp: Response, seq: Long, key: String, f: FrameResult? = null): Response {
        resp.addHeader("X-Frame-Seq", seq.toString())
        resp.addHeader("X-Frame-Age-Ms", ScreenCaptureService.frameStore.ageMs().toString())
        resp.addHeader("Cache-Control", "no-cache")
        if (seq >= 0) resp.addHeader("ETag", FrameMath.etag(seq, key))
        if (f != null) {
            resp.addHeader("X-Capture-Source", f.source)
            resp.addHeader("X-Frame-W", f.w.toString())
            resp.addHeader("X-Frame-H", f.h.toString())
            resp.addHeader("X-Orig-W", f.origW.toString())
            resp.addHeader("X-Orig-H", f.origH.toString())
            f.region?.let { resp.addHeader("X-Region", it.joinToString(",")) }
        }
        return resp
    }

    /** Raw image bytes (no base64, no JSON) with frame metadata in headers. */
    private fun imageResponse(f: FrameResult): Response =
        addFrameHeaders(
            newFixedLengthResponse(Response.Status.OK, f.mime, ByteArrayInputStream(f.bytes), f.bytes.size.toLong()),
            f.seq, f.key, f
        )

    /** A few bytes instead of a whole image when the screen has not changed. */
    private fun unchangedResponse(key: String): Response {
        val seq = currentFrameSeq()
        val resp = newFixedLengthResponse(Response.Status.NOT_MODIFIED, "image/jpeg", "")
        resp.addHeader("X-Unchanged", "1")
        return addFrameHeaders(resp, seq, key)
    }

    private fun frameJson(f: FrameResult): JSONObject = JSONObject().apply {
        put("ok", true)
        put("mime", f.mime)
        put("bytes", f.bytes.size)
        put("orig_w", f.origW)
        put("orig_h", f.origH)
        put("w", f.w)
        put("h", f.h)
        put("source", f.source)
        put("seq", f.seq)
        f.region?.let { put("region", JSONArray(it.toList())) }
        val b64 = Base64.encodeToString(f.bytes, Base64.NO_WRAP)
        put("b64", b64)
        if (f.mime == "image/png") put("png_b64", b64)
    }

    private fun unchangedJson(): JSONObject = JSONObject()
        .put("ok", true).put("unchanged", true)
        .put("seq", currentFrameSeq()).put("source", "mediaprojection")
        .put("frame_age_ms", ScreenCaptureService.frameStore.ageMs())

    private fun captureStatusJson(): JSONObject = JSONObject().apply {
        put("ok", true)
        put("running", ScreenCaptureService.isRunning())
        put("seq", ScreenCaptureService.frameStore.seq)
        put("width", ScreenCaptureService.frameStore.width)
        put("height", ScreenCaptureService.frameStore.height)
        put("frame_age_ms", ScreenCaptureService.frameStore.ageMs())
        put("source", if (ScreenCaptureService.isRunning()) "mediaprojection" else "accessibility")
        // wanted vs running: a mismatch means the user asked for fast capture but
        // MediaProjection consent was lost (app restart, rotation, config change).
        // Without this, an agent silently falls back to the slow screenshot path and
        // concludes the phone is broken rather than unconsented.
        put("wanted", BridgeState.captureWanted)
        // Per-stage counters. When seq stops climbing these say whether frames stopped
        // arriving, whether they are being throttled, or whether conversion is failing.
        if (ScreenCaptureService.isRunning()) {
            put("diag", ScreenCaptureService.diagnostics())
        }
        if (BridgeState.captureWanted && !ScreenCaptureService.isRunning()) {
            put(
                "warning",
                "fast capture is wanted but not running — tap 'Enable fast capture' in " +
                    "the Connect-win app to re-grant MediaProjection consent"
            )
        }
    }

    private fun activityJson(s: AgentActivityTracker.Snapshot): JSONObject = JSONObject().apply {
        put("state", s.state)
        put("message", s.message)
        put("explicit_state", s.explicitState)
        put("last_request_age_ms", s.lastRequestAgeMs ?: JSONObject.NULL)
        put("last_action_age_ms", s.lastActionAgeMs ?: JSONObject.NULL)
        put("heartbeat_age_ms", s.heartbeatAgeMs ?: JSONObject.NULL)
        put("expires_in_s", s.expiresInSeconds ?: JSONObject.NULL)
        put("request_count", s.requestCount)
        put("action_count", s.actionCount)
    }

    override fun serve(session: IHTTPSession): Response {
        val path = session.uri ?: "/"
        val method = session.method

        if (isWebsocketRequested(session)) {
            if (path != "/ws") return err(Response.Status.NOT_FOUND, "unknown websocket endpoint")
            // Never accept credentials in a URL or browser-origin requests.
            if (session.headers["origin"] != null) return err(Response.Status.FORBIDDEN, "browser origin not allowed")
            val token = session.headers["x-bridge-token"]
            if (!BridgeState.verifyToken(context, token)) {
                BridgeState.log("AUTH_FAIL WS /ws")
                return err(Response.Status.UNAUTHORIZED, "invalid X-Bridge-Token")
            }
            if (LiveChat.held) return notice(err(Response.Status.CONFLICT,"USER_PAUSED"))
            if (CallPause.active) return err(Response.Status.SERVICE_UNAVAILABLE, "Paused for a call")
            return super.serve(session)
        }

        // Unauthenticated local health probe
        if (path == "/health" && method == Method.GET) {
            val snap = BridgeState.snapshot.value
            if (BridgeState.verifyToken(context,session.headers["x-bridge-token"])) {
                val health = JSONObject().put("ok", true).put("app", "Connect-win").put("version", BridgeState.VERSION)
                    .put("tunnel_status",snap.tunnelStatus).put("accessibility",BridgeAccessibilityService.instance != null)
                return notice(ok(health.put("attention",LiveChat.attention())))
            }
            return ok(JSONObject().apply {
                put("ok", true)
                put("app", "Connect-win")
                put("version", BridgeState.VERSION)
                put("tunnel_status", snap.tunnelStatus)
                put("accessibility", BridgeAccessibilityService.instance != null)
            })
        }

        // Constant-time token verification (NanoHTTPD lowercases header keys)
        val tokenHeader = session.headers["x-bridge-token"]
            ?: session.headers.entries.firstOrNull { it.key.equals("x-bridge-token", ignoreCase = true) }?.value
            ?: q(session, "token")

        if (!BridgeState.verifyToken(context, tokenHeader)) {
            BridgeState.log("AUTH_FAIL $method $path")
            return err(Response.Status.UNAUTHORIZED, "invalid X-Bridge-Token")
        }

        if (BridgeState.stoppedAll(context)) return err(Response.Status.SERVICE_UNAVAILABLE, "Services stopped")
        authenticated.set(true)
        try {
            if (path.startsWith("/chat/")) {
                if (session.headers["x-bridge-token"] == null || session.headers["origin"] != null)
                    return err(Response.Status.FORBIDDEN,"Chat requires a direct authenticated client")
                return notice(try {
                    val body = if (method == Method.POST) readJson(session) else JSONObject()
                    ok(LiveChat.request(method.name,path,body))
                } catch (_: Exception) { err(Response.Status.BAD_REQUEST,"Invalid chat request or inbox full") })
            }
            val safe = method == Method.GET && path in setOf("/status","/agent/status")
            if (LiveChat.held && !safe && path !in setOf("/reflex/release_all","/reflex/clear")) {
                return notice(err(Response.Status.CONFLICT,if (LiveChat.state()=="stopped") "USER_STOPPED" else "USER_PAUSED"))
            }
            return notice(serveAuthenticated(session,method,path))
        } finally { authenticated.remove() }
    }

    private fun serveAuthenticated(session: IHTTPSession, method: Method, path: String): Response {
        if (CallPause.active && !(method == Method.GET && path in setOf("/status", "/agent/status")) &&
            path !in setOf("/reflex/release_all", "/reflex/clear")) {
            return err(Response.Status.SERVICE_UNAVAILABLE, "Paused for a call; retry after it ends")
        }
        BridgeState.incrementRequests()
        AgentActivity.observeRequest(path, method.name, SystemClock.elapsedRealtime())
        if (method == Method.POST && ((path.startsWith("/gui/") && path != "/gui/screenshot") ||
            path in setOf("/ui/click", "/ui/set-text", "/apps/launch", "/apps/intent", "/run"))) {
            CompanionSignals.gate.action(SystemClock.elapsedRealtime())
        }
        val t0 = System.currentTimeMillis()

        val response = try {
            val resp = dispatch(session, method, path)
            val ms = System.currentTimeMillis() - t0
            if (path != "/admin/audit") {
                BridgeState.log("$method $path -> ${resp.status.requestStatus} (${ms}ms)")
            }
            resp
        } catch (ise: IllegalStateException) {
            BridgeState.log("ERR $method $path: ${ise.message}")
            err(Response.Status.SERVICE_UNAVAILABLE, ise.message ?: "service unavailable")
        } catch (iae: IllegalArgumentException) {
            err(Response.Status.BAD_REQUEST, iae.message ?: "bad request")
        } catch (t: Throwable) {
            BridgeState.log("EXC $method $path: ${t.javaClass.simpleName}: ${t.message}")
            err(Response.Status.INTERNAL_ERROR, "${t.javaClass.simpleName}: ${t.message}")
        }
        com.cid0980.connectwin.overlay.MahiruActivity.record(path, response.status.requestStatus)
        return response
    }

    override fun openWebSocket(handshake: IHTTPSession): WebSocket {
        val token = handshake.headers["x-bridge-token"]
        return object : WebSocket(handshake) {
            private val sendLock = Any()
            @Volatile private var streaming = false
            private var streamThread: Thread? = null

            override fun onOpen() {
                openSockets.add(this)
                BridgeState.log("WS connected")
            }
            override fun onClose(code: WebSocketFrame.CloseCode, reason: String, initiatedByRemote: Boolean) {
                openSockets.remove(this)
                stopStream()
                runCatching { BridgeAccessibilityService.instance?.touchCancelAll() }
                BridgeState.log("WS closed")
            }
            override fun onPong(pong: WebSocketFrame) {}
            override fun onException(exception: IOException) {
                openSockets.remove(this)
                stopStream()
                BridgeState.log("WS error: ${exception.javaClass.simpleName}")
            }

            private fun sendTextSafe(s: String) { synchronized(sendLock) { runCatching { send(s) } } }
            private fun sendBinarySafe(b: ByteArray) { synchronized(sendLock) { runCatching { send(b) } } }

            private fun stopStream() {
                streaming = false
                streamThread?.interrupt()
                streamThread = null
            }

            private fun startStream(fps: Int, maxW: Int, q: Int) {
                stopStream()
                val generation = CallPause.epoch
                if (CallPause.blocked) return
                streaming = true
                streamThread = Thread {
                    val interval = 1000L / fps
                    var lastSeq = -1L
                    while (streaming && isOpen && !CallPause.blocked && generation == CallPause.epoch) {
                        val t0 = System.currentTimeMillis()
                        try {
                            val f = grabFrame(maxW, q)
                            if (CallPause.blocked || generation != CallPause.epoch) break
                            if (f.source != "mediaprojection" || f.seq != lastSeq) {
                                lastSeq = f.seq
                                sendBinarySafe(BinaryProtocol.encodeFrame(f.seq, f.w, f.h, f.origW, f.origH, f.bytes))
                            }
                        } catch (e: Exception) {
                            runCatching { Thread.sleep(100) }
                        }
                        val sleep = interval - (System.currentTimeMillis() - t0)
                        if (sleep > 0) runCatching { Thread.sleep(sleep) }
                    }
                }.apply { isDaemon = true; start() }
            }

            private fun handleBinary(data: ByteArray) {
                val req = BinaryProtocol.decode(data)
                if (req == null) { sendBinarySafe(BinaryProtocol.encodeTouchAck(255, false)); return }
                val type = req[0]; val a = req[1]; val b = req[2]; val c = req[3]; val seq = req[4]
                when (type) {
                    0x01 -> {
                        // Optional trailing since_seq (u32): reply with a 5-byte
                        // UNCHANGED instead of a JPEG when the client already has it.
                        val cur = currentFrameSeq()
                        if (seq >= 0 && cur >= 0 && cur.toInt() == seq) {
                            sendBinarySafe(BinaryProtocol.encodeUnchanged(seq))
                        } else {
                            val f = grabFrame(a, b)
                            sendBinarySafe(BinaryProtocol.encodeFrame(f.seq, f.w, f.h, f.origW, f.origH, f.bytes))
                        }
                    }
                    0x02 -> { requireA11y().touchDown(a, b, c); sendBinarySafe(BinaryProtocol.encodeTouchAck(a, true)) }
                    0x03 -> { requireA11y().touchMove(a, b, c) } // no ack: keep move path minimal
                    0x04 -> { requireA11y().touchUp(a); sendBinarySafe(BinaryProtocol.encodeTouchAck(a, true)) }
                    0x05 -> sendBinarySafe(BinaryProtocol.encodePong(a, System.currentTimeMillis()))
                    0x10, 0x11, 0x12 -> { // sequenced touch: always ack in order
                        val svc = BridgeAccessibilityService.instance
                        if (svc == null) {
                            sendBinarySafe(BinaryProtocol.encodeTouchAckSeq(a, seq, BinaryProtocol.ACK_UNAVAILABLE))
                        } else if (a !in 0 until com.cid0980.connectwin.realtime.ContinuousTouchEngine.MAX_POINTERS) {
                            sendBinarySafe(BinaryProtocol.encodeTouchAckSeq(a, seq, BinaryProtocol.ACK_INVALID))
                        } else {
                            when (type) {
                                0x10 -> svc.touchDown(a, b, c)
                                0x11 -> svc.touchMove(a, b, c)
                                0x12 -> svc.touchUp(a)
                            }
                            sendBinarySafe(BinaryProtocol.encodeTouchAckSeq(a, seq, BinaryProtocol.ACK_QUEUED))
                        }
                    }
                }
                BridgeState.incrementRequests()
            }

            override fun onMessage(message: WebSocketFrame) {
                try {
                    if (!BridgeState.verifyToken(context, token)) {
                        close(WebSocketFrame.CloseCode.PolicyViolation, "token revoked", false)
                        return
                    }
                    if (CallPause.blocked) {
                        stopStream()
                        sendTextSafe(JSONObject().put("ok", false).put("error", if (LiveChat.held) "USER_PAUSED" else "Paused for a call").toString())
                        return
                    }
                    if (message.opCode == WebSocketFrame.OpCode.Binary) {
                        handleBinary(message.binaryPayload)
                        return
                    }
                    val text = message.textPayload
                    require(text.length <= 65536) { "message too large" }
                    val request = JSONObject(text)
                    val op = request.optString("op")
                    val result = when (op) {
                        "ping" -> JSONObject().put("ok", true).put("pong", true).put("t", System.currentTimeMillis())
                        "ui_state" -> requireA11y().uiStateJson(request.optBoolean("full", false)).put("ok", true)
                        "batch" -> runBatch(request)
                        "shot" -> {
                            val since = if (request.has("since_seq")) request.optLong("since_seq") else null
                            if (FrameMath.isUnchanged(since, currentFrameSeq())) {
                                unchangedJson()
                            } else {
                                val f = grabFrame(
                                    request.optInt("max_width", DEFAULT_SHOT_WIDTH).coerceIn(160, 1080),
                                    request.optInt("quality", 60).coerceIn(20, 90),
                                    request.optString("region", "").ifEmpty { null },
                                    request.optString("format", "jpg")
                                )
                                if (request.optBoolean("binary", false) && f.mime == "image/jpeg") {
                                    // Image goes as a binary 0x81 frame (no base64); this
                                    // JSON reply only carries the metadata.
                                    sendBinarySafe(BinaryProtocol.encodeFrame(f.seq, f.w, f.h, f.origW, f.origH, f.bytes))
                                    JSONObject().put("ok", true).put("binary", true).put("seq", f.seq)
                                        .put("w", f.w).put("h", f.h).put("source", f.source)
                                        .put("bytes", f.bytes.size)
                                } else {
                                    frameJson(f)
                                }
                            }
                        }
                        "touch_down" -> { requireA11y().touchDown(request.optInt("pointer", 0), request.getInt("x"), request.getInt("y")); JSONObject().put("ok", true) }
                        "touch_move" -> { requireA11y().touchMove(request.optInt("pointer", 0), request.getInt("x"), request.getInt("y")); JSONObject().put("ok", true) }
                        "touch_up" -> { requireA11y().touchUp(request.optInt("pointer", 0)); JSONObject().put("ok", true) }
                        "touch_press" -> { requireA11y().touchPress(request.optInt("pointer", 0), request.getInt("x"), request.getInt("y"), request.optLong("hold_ms", 80)); JSONObject().put("ok", true) }
                        "touch_cancel" -> { requireA11y().touchCancelAll(); JSONObject().put("ok", true) }
                        "touch_state" -> requireA11y().touchState()
                        "touch_tick" -> { requireA11y().setTouchTickMs(request.optLong("tick_ms", 16)); JSONObject().put("ok", true) }
                        "stream_start" -> {
                            val fps = request.optInt("fps", 15).coerceIn(1, 60)
                            startStream(fps, request.optInt("max_width", 480).coerceIn(160, 1080), request.optInt("quality", 55).coerceIn(20, 90))
                            JSONObject().put("ok", true).put("streaming", true).put("fps", fps)
                                .put("capture_running", ScreenCaptureService.isRunning())
                        }
                        "stream_stop" -> { stopStream(); JSONObject().put("ok", true).put("streaming", false) }
                        "capture_status" -> captureStatusJson()
                        "reflex_list" -> ReflexEngine.listJson()
                        "reflex_add" -> ReflexEngine.addRule(request.optJSONObject("rule") ?: request)
                        "reflex_remove" -> JSONObject().put("ok", ReflexEngine.removeRule(request.optString("id")))
                        "reflex_enable" -> { ReflexEngine.setEnabled(request.optBoolean("enabled", true)); JSONObject().put("ok", true) }
                        else -> throw IllegalArgumentException("unknown op")
                    }
                    if (request.has("id")) result.put("id", request.get("id"))
                    BridgeState.incrementRequests()
                    BridgeState.log("WS $op")
                    if (op !in setOf("ping", "capture_status", "touch_state")) {
                        com.cid0980.connectwin.overlay.MahiruActivity.record("/$op", if (result.optBoolean("ok", true)) 200 else 400)
                    }
                    sendTextSafe(result.put("attention", LiveChat.attention()).toString())
                } catch (e: Exception) {
                    sendTextSafe(JSONObject().put("ok", false).put("error", e.message ?: "request failed").toString())
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Closed-loop batch helpers. Kept deliberately free of any network access:
    // everything here runs on the phone so a poll costs a few milliseconds instead
    // of a 300-800 ms tunnel round trip.
    // ------------------------------------------------------------------

    /** Sample a pixel from the live frame store, in whichever coordinate space asked. */
    private fun samplePixel(x: Int, y: Int, normalized: Boolean): Int? {
        val store = ScreenCaptureService.frameStore
        return store.use { bmp ->
            val px = if (normalized) (x * bmp.width).toInt() else x
            val py = if (normalized) (y * bmp.height).toInt() else y
            if (px !in 0 until bmp.width || py !in 0 until bmp.height) -1
            else bmp.getPixel(px.coerceIn(0, bmp.width - 1), py.coerceIn(0, bmp.height - 1))
        }?.takeIf { it != -1 }
    }

    private fun colorClose(pixel: Int, target: Int, tol: Int): Boolean {
        val dr = kotlin.math.abs(android.graphics.Color.red(pixel) - android.graphics.Color.red(target))
        val dg = kotlin.math.abs(android.graphics.Color.green(pixel) - android.graphics.Color.green(target))
        val db = kotlin.math.abs(android.graphics.Color.blue(pixel) - android.graphics.Color.blue(target))
        return dr <= tol && dg <= tol && db <= tol
    }

    private fun parseColorOrNull(v: String?): Int? = v?.let {
        runCatching { android.graphics.Color.parseColor(if (it.startsWith("#")) it else "#$it") }.getOrNull()
    }

    /**
     * wait_until: block on the phone until a screen condition holds.
     *
     * condition: {"type":"pixel","x":0.5,"y":0.5,"color":"#ff0000","tolerance":30}
     *            {"type":"change"}        - until the frame differs from the entry frame
     *            {"type":"stable","ms":300} - until the frame stops changing
     * "change" is the important one: it turns "tap then wait to see if anything
     * happened" from N round trips into one.
     */
    private fun waitUntilStep(st: JSONObject): JSONObject {
        val cond = st.optJSONObject("condition") ?: JSONObject().put("type", "change")
        val timeout = st.optLong("timeout_ms", 3000L).coerceIn(50L, 30_000L)
        val poll = st.optLong("poll_ms", 40L).coerceIn(10L, 500L)
        val type = cond.optString("type", "change")
        val t0 = System.currentTimeMillis()
        val store = ScreenCaptureService.frameStore
        val startSeq = store.seq
        var baseline: IntArray? = null
        var stableSince = 0L
        var lastSig: Int? = null

        while (System.currentTimeMillis() - t0 < timeout) {
            when (type) {
                "pixel" -> {
                    val x = cond.optInt("x", 0); val y = cond.optInt("y", 0)
                    val nrm = cond.optBoolean("normalized", true)
                    val target = parseColorOrNull(cond.optString("color", ""))
                    val tol = cond.optInt("tolerance", 30)
                    val px = samplePixel(x, y, nrm)
                    if (px != null && target != null && colorClose(px, target, tol)) {
                        return JSONObject().put("ok", true).put("matched", true)
                            .put("elapsed_ms", System.currentTimeMillis() - t0)
                            .put("pixel", String.format("#%06X", px and 0xFFFFFF))
                    }
                }
                "change" -> {
                    val seq = store.seq
                    if (seq != startSeq) {
                        return JSONObject().put("ok", true).put("changed", true)
                            .put("elapsed_ms", System.currentTimeMillis() - t0)
                            .put("frames", seq - startSeq)
                    }
                }
                "stable" -> {
                    val sig = store.use { bmp -> fingerprint(bmp) }
                    val wantMs = cond.optLong("ms", 300L)
                    if (sig != null) {
                        if (sig != lastSig) { lastSig = sig; stableSince = System.currentTimeMillis() }
                        else if (System.currentTimeMillis() - stableSince >= wantMs) {
                            return JSONObject().put("ok", true).put("stable", true)
                                .put("elapsed_ms", System.currentTimeMillis() - t0)
                        }
                    }
                }
                else -> throw IllegalArgumentException("Unknown wait_until type: $type")
            }
            Thread.sleep(poll)
        }
        return JSONObject().put("ok", false).put("timed_out", true).put("type", type)
            .put("elapsed_ms", System.currentTimeMillis() - t0)
    }

    /** Cheap sparse fingerprint: 16x16 grid of luminance, enough to detect any real change. */
    private fun fingerprint(bmp: android.graphics.Bitmap): Int {
        var h = 17
        val gx = 16; val gy = 16
        for (i in 0 until gx) {
            for (j in 0 until gy) {
                val px = bmp.getPixel(
                    (i * (bmp.width - 1) / (gx - 1)).coerceIn(0, bmp.width - 1),
                    (j * (bmp.height - 1) / (gy - 1)).coerceIn(0, bmp.height - 1)
                )
                h = h * 31 + (android.graphics.Color.red(px) shr 4) * 289 +
                    (android.graphics.Color.green(px) shr 4) * 17 + (android.graphics.Color.blue(px) shr 4)
            }
        }
        return h
    }

    /** settle: wait for the screen to stop changing, i.e. an animation finished. */
    private fun settleStep(st: JSONObject): JSONObject {
        val timeout = st.optLong("timeout_ms", 3000L).coerceIn(50L, 20_000L)
        val quietMs = st.optLong("quiet_ms", 250L).coerceIn(20L, 5000L)
        val store = ScreenCaptureService.frameStore
        val t0 = System.currentTimeMillis()
        var last: Int? = null
        var lastChange = t0
        while (System.currentTimeMillis() - t0 < timeout) {
            val sig = store.use { fingerprint(it) }
            if (sig != null && sig != last) { last = sig; lastChange = System.currentTimeMillis() }
            if (System.currentTimeMillis() - lastChange >= quietMs) {
                return JSONObject().put("ok", true).put("settled", true)
                    .put("quiet_ms", System.currentTimeMillis() - lastChange)
                    .put("elapsed_ms", System.currentTimeMillis() - t0)
            }
            Thread.sleep(30L)
        }
        return JSONObject().put("ok", false).put("timed_out", true)
            .put("elapsed_ms", System.currentTimeMillis() - t0)
    }

    /** assert: fail the batch if a condition does NOT hold. For "did my tap land?" */
    private fun assertStep(st: JSONObject): JSONObject {
        val cond = st.optJSONObject("condition")
            ?: JSONObject().put("type", "change")
        val type = cond.optString("type", "change")
        return when (type) {
            "pixel" -> {
                val x = cond.optInt("x", 0); val y = cond.optInt("y", 0)
                val nrm = cond.optBoolean("normalized", true)
                val target = parseColorOrNull(cond.optString("color", ""))
                val tol = cond.optInt("tolerance", 30)
                val px = samplePixel(x, y, nrm)
                val good = px != null && target != null && colorClose(px, target, tol)
                JSONObject().put("ok", good).put("assert", "pixel").put("matched", good)
                    .put("pixel", px?.let { String.format("#%06X", it and 0xFFFFFF) })
            }
            else -> JSONObject().put("ok", true).put("assert", type).put("skipped", "unsupported")
        }
    }

    /** Re-execute one step for the repeat feature, sharing the same code path. */
    private fun executeRepeatStep(st: JSONObject, op: String) {
        when (op) {
            "click", "tap" -> requireA11y().tap(st.getInt("x"), st.getInt("y"), st.optLong("duration_ms", 55L))
            "longpress" -> requireA11y().longPress(st.getInt("x"), st.getInt("y"), st.optLong("duration_ms", 550L))
            "swipe" -> requireA11y().swipe(
                st.getInt("x1"), st.getInt("y1"), st.getInt("x2"), st.getInt("y2"),
                st.optLong("duration_ms", 280L)
            )
            "hold" -> requireA11y().touchPress(
                st.optInt("pointer", 0), st.getInt("x"), st.getInt("y"),
                st.optLong("duration_ms", 400L)
            )
            "touch" -> {
                val a11y = requireA11y(); val p = st.optInt("pointer", 0)
                when (st.optString("action", "press")) {
                    "down" -> a11y.touchDown(p, st.getInt("x"), st.getInt("y"))
                    "move" -> a11y.touchMove(p, st.getInt("x"), st.getInt("y"))
                    "up" -> a11y.touchUp(p)
                    "cancel" -> a11y.touchCancelAll()
                    else -> a11y.touchPress(p, st.getInt("x"), st.getInt("y"), st.optLong("hold_ms", 80L))
                }
            }
            "key", "keys", "global" -> requireA11y().triggerGlobalAction(
                st.optString("action", st.optString("combo", "back"))
            )
            "ui_click" -> requireA11y().uiClick(
                ref = if (st.has("ref")) st.optInt("ref") else null,
                text = st.optString("text", "").ifEmpty { null },
                desc = st.optString("desc", "").ifEmpty { null },
                resId = st.optString("id", "").ifEmpty { null },
                exact = st.optBoolean("exact", false),
                index = st.optInt("index", 0),
                longClick = st.optBoolean("long", false),
                method = st.optString("method", "auto")
            )
            "sleep" -> Thread.sleep(
                (if (st.has("ms")) st.optLong("ms") else (st.optDouble("s", 0.4) * 1000.0).toLong())
                    .coerceIn(10L, 20_000L)
            )
            else -> Unit
        }
    }

    private fun runBatch(b: JSONObject): JSONObject {
            val steps = b.optJSONArray("steps") ?: throw IllegalArgumentException("Missing steps array")
            require(steps.length() <= 100) { "Maximum 100 batch steps" }
            val stopOnError = b.optBoolean("stop_on_error", true)
            val outArr = JSONArray()
            val tStart = System.currentTimeMillis()

            val generation = CallPause.epoch
            fun checkCall() = check(!CallPause.blocked && generation == CallPause.epoch) { "Batch interrupted by call or local pause" }
            require(steps.length() <= 2000) { "Batch too large" }
            for (i in 0 until steps.length()) {
                checkCall()
                val st = steps.getJSONObject(i)
                val op = st.optString("op", "").lowercase()
                val stStart = System.currentTimeMillis()
                try {
                    val stepRes: JSONObject = when (op) {
                        "click", "tap" -> {
                            val okTap = requireA11y().tap(
                                st.getInt("x"),
                                st.getInt("y"),
                                st.optLong("duration_ms", 55L)
                            )
                            JSONObject().put("ok", okTap)
                        }
                        "timed_gesture" -> {
                            val strokes = st.optJSONArray("strokes") ?: throw IllegalArgumentException("Missing strokes")
                            JSONObject().put("ok", requireA11y().timedGesture(strokes))
                        }
                        "longpress" -> {
                            val okLp = requireA11y().longPress(
                                st.getInt("x"),
                                st.getInt("y"),
                                st.optLong("duration_ms", 550L)
                            )
                            JSONObject().put("ok", okLp)
                        }
                        "swipe" -> {
                            val okSw = requireA11y().swipe(
                                st.getInt("x1"), st.getInt("y1"),
                                st.getInt("x2"), st.getInt("y2"),
                                st.optLong("duration_ms", 280L)
                            )
                            JSONObject().put("ok", okSw)
                        }
                        "scroll" -> requireA11y().scrollScreen(st.optInt("dy", -2))
                        "ui_click" -> requireA11y().uiClick(
                            ref = if (st.has("ref")) st.optInt("ref") else null,
                            text = st.optString("text", "").ifEmpty { null },
                            desc = st.optString("desc", "").ifEmpty { null },
                            resId = st.optString("id", "").ifEmpty { null },
                            exact = st.optBoolean("exact", false),
                            index = st.optInt("index", 0),
                            longClick = st.optBoolean("long", false),
                            method = st.optString("method", "auto"),
                            expectText = st.optString("expect_text", "").ifEmpty { null },
                            expectTimeoutMs = st.optLong("expect_timeout_ms", 3000)
                        )
                        "set_text", "type" -> requireA11y().uiSetText(
                            value = st.optString("text", ""),
                            ref = if (st.has("ref")) st.optInt("ref") else null,
                            target = st.optString("target", "").ifEmpty { null },
                            resId = st.optString("id", "").ifEmpty { null },
                            append = st.optBoolean("append", false),
                            submit = st.optBoolean("submit", false)
                        )
                        "key", "keys", "global" -> {
                            val act = st.optString("action", st.optString("combo", "back"))
                            JSONObject().put("ok", requireA11y().triggerGlobalAction(act)).put("action", act)
                        }
                        "open" -> PhoneController.openTarget(context, st.getString("target"))
                        "wait" -> requireA11y().uiWait(
                            text = st.optString("text", "").ifEmpty { null },
                            desc = st.optString("desc", "").ifEmpty { null },
                            resId = st.optString("id", "").ifEmpty { null },
                            gone = st.optBoolean("gone", false),
                            timeoutMs = st.optLong("timeout_ms", 5000L),
                            includeState = st.optBoolean("state", true)
                        )
                        "sleep" -> {
                            val ms = if (st.has("ms")) st.optLong("ms")
                            else (st.optDouble("s", 0.4) * 1000.0).toLong()
                            Thread.sleep(ms.coerceIn(10L, 20_000L))
                            JSONObject().put("ok", true).put("slept_ms", ms)
                        }
                        "ui_state" -> requireA11y().uiStateJson().put("ok", true)
                        // NEW (game path): hold a finger at a point for a duration, then
                        // release. Distinct from `click` (a tap) and `swipe` (a one-shot
                        // linear gesture): this keeps the finger DOWN the whole time, which
                        // is what virtual joysticks / aim sticks / "press and hold" buttons
                        // require. Previously an agent had to interleave `touch` down/up
                        // steps and hope the batch kept them alive.
                        "hold" -> {
                            val x = st.getInt("x"); val y = st.getInt("y")
                            val holdMs = st.optLong("duration_ms", 400L).coerceIn(20L, 10_000L)
                            val ptr = st.optInt("pointer", 0)
                            val a11yHold = requireA11y()
                            a11yHold.touchPress(ptr, x, y, holdMs)
                            JSONObject().put("ok", true)
                                .put("held_ms", holdMs).put("pointer", ptr)
                                .put("at", JSONArray(listOf(x, y)))
                        }
                        // NEW (game path): press -> drag through waypoints -> release, in a
                        // single dispatched gesture. Waypoints are [x,y] pairs. This is the
                        // primitive an agent needs for camera pans, sliders and joystick
                        // vectors without 60 HTTP round-trips per second.
                        "drag_path" -> {
                            val pts = st.optJSONArray("points")
                                ?: throw IllegalArgumentException("Missing points [[x,y],...]")
                            require(pts.length() in 2..40) { "drag_path needs 2..40 points" }
                            val flat = IntArray(pts.length() * 2)
                            for (k in 0 until pts.length()) {
                                val pair = pts.getJSONArray(k)
                                flat[k * 2] = pair.getInt(0)
                                flat[k * 2 + 1] = pair.getInt(1)
                            }
                            JSONObject()
                                .put("ok", requireA11y().dragPath(flat, st.optLong("duration_ms", 500L)))
                                .put("waypoints", pts.length())
                        }
                        "touch" -> {
                            val a11y = requireA11y()
                            val p = st.optInt("pointer", 0)
                            when (st.optString("action", "press")) {
                                "down" -> a11y.touchDown(p, st.getInt("x"), st.getInt("y"))
                                "move" -> a11y.touchMove(p, st.getInt("x"), st.getInt("y"))
                                "up" -> a11y.touchUp(p)
                                "cancel" -> a11y.touchCancelAll()
                                else -> a11y.touchPress(p, st.getInt("x"), st.getInt("y"), st.optLong("hold_ms", 80L))
                            }
                            JSONObject().put("ok", true)
                        }
                        // ------------------------------------------------------------------
                        // Closed-loop batch ops. The whole point of batching is that the
                        // expensive thing (the tunnel) is paid ONCE, so a sequence must be
                        // able to *wait for the phone* instead of returning to me between
                        // steps. Without these, "tap until the screen changes" still costs
                        // one round trip per attempt, which is the exact cost batching was
                        // supposed to remove.
                        // ------------------------------------------------------------------
                        "wait_until" -> waitUntilStep(st)
                        "settle" -> settleStep(st)
                        "assert" -> assertStep(st)
                        "shot" -> {
                            val region = st.optString("region", "").ifEmpty { null }
                            val bw = st.optInt("max_width", DEFAULT_SHOT_WIDTH)
                            val bq = st.optInt("quality", DEFAULT_SHOT_QUALITY)
                            val bf = st.optString("format", "jpg").lowercase()
                            val since = if (st.has("since_seq")) st.optLong("since_seq") else null
                            if (FrameMath.isUnchanged(since, currentFrameSeq())) unchangedJson()
                            else frameJson(grabFrame(bw, bq, region, bf, st.optBoolean("fresh", false)))
                        }
                        else -> throw IllegalArgumentException("Unknown batch op: $op")
                    }
                    checkCall()
                    stepRes.put("i", i)
                    stepRes.put("op", op)
                    stepRes.put("ms", System.currentTimeMillis() - stStart)
                    outArr.put(stepRes)
                    if (!stepRes.optBoolean("ok", true) && stopOnError) break
                    // repeat: {"op":"...","repeat":N} or on any step. Re-runs THIS step
                    // N-1 more times without any network traffic, bounded by
                    // repeat_max_ms so a runaway cannot hang the tunnel request.
                    val reps = st.optInt("repeat", 1)
                    if (reps > 1) {
                        val deadline = System.currentTimeMillis() +
                            st.optLong("repeat_max_ms", 15_000L).coerceIn(100L, 120_000L)
                        var n = 1
                        while (n < reps.coerceAtMost(500) && System.currentTimeMillis() < deadline) {
                            checkCall()
                            executeRepeatStep(st, op)
                            n++
                            if (st.has("repeat_gap_ms")) Thread.sleep(st.optLong("repeat_gap_ms").coerceIn(0L, 5000L))
                        }
                        stepRes.put("repeats_done", n)
                        stepRes.put("ms", System.currentTimeMillis() - stStart)
                    }
                } catch (e: Exception) {
                    outArr.put(JSONObject().apply {
                        put("i", i)
                        put("op", op)
                        put("ok", false)
                        put("ms", System.currentTimeMillis() - stStart)
                        put("error", e.message ?: "step failed")
                    })
                    if (stopOnError) break
                }
            }

            return JSONObject().apply {
                put("steps", outArr)
                put("ran", outArr.length())
                put("of", steps.length())
                put("ms", System.currentTimeMillis() - tStart)
            }
    }

    private fun dispatch(session: IHTTPSession, method: Method, path: String): Response {
        // ==============================================================
        // Recovery helper for a dead AccessibilityService binding. An app cannot
        // re-bind its own accessibility service (that needs WRITE_SECURE_SETTINGS),
        // but it can open the exact settings screen so the operator only has to
        // toggle one switch instead of navigating there manually.
        if (path == "/a11y/fix" && method == Method.POST) {
            val live = BridgeAccessibilityService.instance != null
            if (live) {
                return ok(JSONObject().put("ok", true).put("needed", false)
                    .put("accessibility_live", true))
            }
            val i = android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(i)
            return ok(JSONObject().put("ok", true).put("needed", true)
                .put("opened", "Settings -> Accessibility")
                .put("instruction", "Toggle Connect-win OFF then ON. Only an on-device tap " +
                    "can rebind the service; automation cannot do this step."))
        }

        // 1. STATUS, VITALS & AUDIT
        // ==============================================================
        if (path == "/status" && method == Method.GET) {
            val snap = BridgeState.snapshot.value
            val uptimeSec = if (snap.startedAtMs > 0) (System.currentTimeMillis() - snap.startedAtMs) / 1000 else 0
            return ok(JSONObject().apply {
                put("ok", true)
                put("app", "Connect-win")
                put("version", BridgeState.VERSION)
                put("platform", "android")
                put("uptime_s", uptimeSec)
                put("requests", snap.requestCount)
                put("tunnel_status", snap.tunnelStatus)
                put("tunnel_url", snap.tunnelUrl ?: JSONObject.NULL)
                put("permissions", PhoneController.permissionsStatus(context))
                put("device", PhoneController.deviceStatus(context))
                put("notifications_active", BridgeNotificationService.instance?.listNotificationsJson(false)?.optInt("active_count", 0) ?: 0)
                put("call_paused", CallPause.active)
                put("agent_activity", activityJson(AgentActivity.snapshot(SystemClock.elapsedRealtime())))
                put("capture", captureStatusJson())
            })
        }

        if (path == "/agent/status" && method == Method.GET) {
            return ok(JSONObject().put("ok", true)
                .put("touch_checks", JSONObject(CompanionSignals.gate.counts()))
                .put("activity", activityJson(AgentActivity.snapshot(SystemClock.elapsedRealtime()))))
        }

        if (path == "/agent/status" && method == Method.POST) {
            val b = readJson(session)
            val state = b.optString("state", "working")
            val message = b.optString("message", "")
            val ttl = if (b.has("ttl_ms")) b.optLong("ttl_ms") else null
            val now = SystemClock.elapsedRealtime()
            val progress = if (b.has("steps")) {
                val items = requireNotNull(b.optJSONArray("steps")) { "steps must be an array" }
                require(items.length() in 1..8 && b.has("completed")) { "Expected 1–8 steps and a completed count" }
                TaskSteps((0 until items.length()).map { requireNotNull(items.opt(it) as? String) }, (b.opt("completed") as? Int) ?: -1)
            } else {
                require(!b.has("completed")) { "completed requires steps" }
                null
            }
            val snap = AgentActivity.setAgent(state, message, now, ttl, progress)
            when (snap.state) {
                "working" -> CompanionSignals.gate.working(now, (snap.expiresInSeconds ?: 6) * 1000L)
                "done" -> CompanionSignals.complete(now)
                else -> CompanionSignals.gate.stop()
            }
            BridgeState.log("AGENT ${snap.state}: ${snap.message}")
            return ok(JSONObject().put("ok", true).put("activity", activityJson(snap)))
        }

        if (path == "/system-info" && method == Method.GET) {
            return ok(PhoneController.deviceStatus(context))
        }

        if (path == "/admin/audit" && method == Method.GET) {
            val lines = q(session, "lines")?.toIntOrNull() ?: 60
            return ok(JSONObject().put("lines", JSONArray(BridgeState.recentAudit(lines))))
        }

        // ==============================================================
        // 2. SCREENSHOTS (/shot base64 JSON + /screenshot raw bytes)
        // ==============================================================
        if ((path == "/screenshot" || path == "/gui/screenshot") && method == Method.GET) {
            // Raw image bytes. Default width 0 = the native fast-capture width (no
            // rescale). Region and PNG now use the fast path too when capture is on.
            val region = q(session, "region")
            val fmt = (q(session, "format") ?: "jpg").lowercase()
            val maxW = q(session, "max_width")?.toIntOrNull() ?: 0
            val qual = q(session, "quality")?.toIntOrNull() ?: 75
            val key = frameKey(maxW, qual, FrameMath.parseRegion(region), fmt == "png")
            if (callerHasFrame(session, sinceSeq(session), key)) return unchangedResponse(key)
            return imageResponse(grabFrame(maxW, qual, region, fmt, q(session, "fresh") == "true"))
        }

        if (path == "/shot" && (method == Method.POST || method == Method.GET)) {
            // JSON + base64, kept for agents that can only read JSON. Prefer
            // GET /capture/frame (raw bytes, ~25% smaller on the wire).
            val body = if (method == Method.POST) readJson(session) else JSONObject()
            val region = body.optString("region", "").ifEmpty { q(session, "region") }
            val maxW = if (body.has("max_width")) body.optInt("max_width") else (q(session, "max_width")?.toIntOrNull() ?: DEFAULT_SHOT_WIDTH)
            val fmt = body.optString("format", q(session, "format") ?: "jpg").lowercase()
            val qual = body.optInt("quality", q(session, "quality")?.toIntOrNull() ?: DEFAULT_SHOT_QUALITY)
            val fresh = body.optBoolean("fresh", q(session, "fresh") == "true")
            val key = frameKey(maxW, qual, FrameMath.parseRegion(region), fmt == "png")
            if (callerHasFrame(session, sinceSeq(session, body), key)) return ok(unchangedJson())
            return ok(frameJson(grabFrame(maxW, qual, region, fmt, fresh)))
        }

        // ==============================================================
        // 3. UI ACCESSIBILITY DOM (/ui/state, /ui/tree, /ui/click, /ui/set-text, /ui/wait)
        // ==============================================================
        if (path == "/ui/state" && method == Method.GET) {
            return ok(requireA11y().uiStateJson(q(session, "full") == "true"))
        }

        if (path == "/ui/tree" && method == Method.GET) {
            val all = q(session, "all") == "true" || q(session, "all") == "1"
            return ok(requireA11y().uiTreeJson(all))
        }

        if (path == "/ui/click" && method == Method.POST) {
            val b = readJson(session)
            return ok(
                requireA11y().uiClick(
                    ref = if (b.has("ref")) b.optInt("ref") else null,
                    text = b.optString("text", "").ifEmpty { null },
                    desc = b.optString("desc", "").ifEmpty { null },
                    resId = b.optString("id", "").ifEmpty { null },
                    exact = b.optBoolean("exact", false),
                    index = b.optInt("index", 0),
                    longClick = b.optBoolean("long", false),
                    method = b.optString("method", "auto"),
                    expectText = b.optString("expect_text", "").ifEmpty { null },
                    expectTimeoutMs = b.optLong("expect_timeout_ms", 3000)
                )
            )
        }

        if (path == "/ui/set-text" && method == Method.POST) {
            val b = readJson(session)
            return ok(
                requireA11y().uiSetText(
                    value = b.optString("text", ""),
                    ref = if (b.has("ref")) b.optInt("ref") else null,
                    target = b.optString("target", "").ifEmpty { null },
                    resId = b.optString("id", "").ifEmpty { null },
                    append = b.optBoolean("append", false),
                    submit = b.optBoolean("submit", false)
                )
            )
        }

        if (path == "/ui/wait" && method == Method.POST) {
            val b = readJson(session)
            return ok(
                requireA11y().uiWait(
                    text = b.optString("text", "").ifEmpty { null },
                    desc = b.optString("desc", "").ifEmpty { null },
                    resId = b.optString("id", "").ifEmpty { null },
                    gone = b.optBoolean("gone", false),
                    timeoutMs = b.optLong("timeout_ms", 6000L),
                    // state=false skips the full screen tree in the reply (smaller,
                    // faster through the tunnel when you only need "did it appear").
                    includeState = b.optBoolean("state", true)
                )
            )
        }

        // ==============================================================
        // 4. GESTURES & ONE-CALL /gui/batch SPEED LAYER
        // ==============================================================
        if ((path == "/gui/click" || path == "/gui/click2" || path == "/gui/safeclick") && method == Method.POST) {
            val b = readJson(session)
            val x = b.getInt("x")
            val y = b.getInt("y")
            val dur = b.optLong("duration_ms", if (path == "/gui/click2") 110L else 55L)
            val a11y = requireA11y()
            // verify=1: report whether the screen actually changed, not just that
            // Android accepted the touch. A tap can return true while doing nothing
            // (loading overlay, modal, dead space) — that ambiguity is what makes remote
            // automation wander off. Opt-in so the unverified hot path stays cheap.
            if (b.optBoolean("verify", false)) {
                val gp = android.graphics.Path().apply { moveTo(x.toFloat(), y.toFloat()) }
                val g = android.accessibilityservice.GestureDescription.Builder()
                    .addStroke(
                        android.accessibilityservice.GestureDescription.StrokeDescription(gp, 0L, dur)
                    )
                    .build()
                val res = a11y.dispatchAndVerify(
                    g,
                    path.removePrefix("/gui/").removePrefix("/"),
                    waitMs = b.optLong("wait_ms", 400L)
                )
                return ok(
                    res.put("ok", res.optBoolean("dispatched"))
                        .put("clicked", JSONArray(listOf(x, y)))
                )
            }
            val okTap = a11y.tap(x, y, dur)
            return ok(JSONObject().put("ok", okTap).put("clicked", JSONArray(listOf(x, y))))
        }

        // Diagnose WHY a point did or did not respond, without touching it.
        // Born from a control that ignored 11 taps while neighbours in the same panel
        // worked: verify=1 can say "nothing changed" but not whether the point was a
        // real view, dead space, or an inert image inside a Unity/Flutter surface.
        // Knowing that is the difference between fixing the cause and guessing at coords.
        if (path == "/gui/probe" && method == Method.POST) {
            val b = readJson(session)
            val x = b.getInt("x")
            val y = b.getInt("y")
            val a11y = requireA11y()
            val res = JSONObject()
            res.put("point", JSONArray(listOf(x, y)))
            val (sw, sh) = a11y.screenSize()
            res.put("screen", JSONArray(listOf(sw, sh)))

            // Is it inside the screen at all? Off-screen taps are dispatched happily
            // by Android and silently do nothing.
            val inBounds = x in 0 until sw && y in 0 until sh
            res.put("in_bounds", inBounds)
            if (!inBounds) {
                res.put("verdict", "out_of_bounds")
                res.put(
                    "hint",
                    "Android dispatches off-screen gestures successfully, so this looks " +
                        "identical to a working tap unless you check. Remember screenshots " +
                        "are commonly half physical resolution."
                )
            }

            // Is there an accessibility node at this point? A hit means a real view was
            // there and can be reported as not-clickable/enabled, which is decisive.
            var verdict = if (inBounds) "unknown" else "out_of_bounds"
            var nodeInfo: JSONObject? = null
            try {
                val root = a11y.rootInActiveWindow
                if (root == null) {
                    res.put("nodes", 0)
                } else {
                    val hits = ArrayList<android.view.accessibility.AccessibilityNodeInfo>()
                    fun walk(n: android.view.accessibility.AccessibilityNodeInfo, depth: Int) {
                        if (depth > 40) return
                        val r = android.graphics.Rect()
                        n.getBoundsInScreen(r)
                        if (r.contains(x, y)) hits.add(n)
                        for (i in 0 until n.childCount) {
                            val c = n.getChild(i) ?: continue
                            walk(c, depth + 1)
                        }
                    }
                    walk(root, 0)
                    res.put("nodes", hits.size)
                    // A node whose bounds are the whole screen is a container, not a target.
                    // Observed first-hand: every probe point in this game returned the same
                    // fullscreen android.view.View, so "nodes" was always 6 and the verdict
                    // was always node_not_clickable - for a working close button and an
                    // inert game button alike. A probe that returns the same answer for
                    // opposite situations is worse than no probe: it inherits the false
                    // confidence of verify without any of its evidence.
                    val screenArea = sw.toLong() * sh.toLong()
                    val meaningful = hits.filter { n ->
                        val r = android.graphics.Rect(); n.getBoundsInScreen(r)
                        val area = r.width().toLong() * r.height().toLong()
                        area < screenArea * 9L / 10L
                    }
                    res.put("container_only", meaningful.isEmpty() && hits.isNotEmpty())
                    if (meaningful.isNotEmpty()) {
                        // Deepest real node wins - but a non-clickable label is not the
                        // answer. Verified on-device: probing the "Wi-Fi" row of Settings
                        // returned node_not_clickable because the deepest node was a
                        // TextView child, yet tapping it navigated fine, because the
                        // clickable LinearLayout parent handled the touch. Reporting the
                        // label as "not clickable" invites an agent to skip a perfectly
                        // good control. So prefer the deepest CLICKABLE node among the
                        // hits, and only fall back to a non-clickable one if none exists.
                        val clickable = meaningful.filter { it.isClickable && it.isEnabled }
                        val n = (clickable.lastOrNull() ?: meaningful.last())
                        nodeInfo = JSONObject().apply {
                            put("class", n.className?.toString() ?: "")
                            put("text", n.text?.toString() ?: "")
                            put("desc", n.contentDescription?.toString() ?: "")
                            put("clickable", n.isClickable)
                            put("enabled", n.isEnabled)
                            put("visible", n.isVisibleToUser)
                            val r = android.graphics.Rect(); n.getBoundsInScreen(r)
                            put("bounds", JSONArray(listOf(r.left, r.top, r.right, r.bottom)))
                        }
                        res.put("node", nodeInfo)
                        verdict = when {
                            !n.isVisibleToUser -> "node_invisible"
                            !n.isEnabled -> "node_disabled"
                            n.isClickable -> "node_clickable"
                            clickable.isNotEmpty() -> "node_clickable"
                            else -> "node_not_clickable"
                        }
                    } else if (hits.isNotEmpty()) {
                        verdict = "container_only"
                    } else {
                        verdict = "no_node"
                    }
                }
            } catch (e: Exception) {
                res.put("node_error", e.message ?: "unknown")
            }

            // Frame freshness: "unchanged" means nothing if capture is stalled.
            val age = ScreenCaptureService.frameStore.ageMs()
            res.put("frame_age_ms", age)
            res.put("capture_healthy", age in 0L..1500L)

            res.put("verdict", verdict)
            res.put("hint", when (verdict) {
                "node_clickable" ->
                    "A clickable native view is here; a tap should work. If it did not, " +
                        "try verify=1 to time the response, and check for an overlay."
                "node_not_clickable" ->
                    "A native view is here but is not clickable or does not handle input " +
                        "itself. Tapping it is likely ignored; its parent may handle the tap."
                "node_disabled" -> "The view here is disabled; taps will be swallowed."
                "node_invisible" -> "The view here is not visible to the user."
                "container_only" ->
                    "Only fullscreen containers claim this point, so accessibility cannot " +
                        "tell you whether it is a real control. The UI is custom-drawn inside " +
                        "a native shell. Treat every point as unknown and rely on tapping plus " +
                        "a verified response."
                "no_node" ->
                    "No native view at this point: this is a custom-drawn surface (Unity, " +
                        "Flutter, Canvas, video). Hit testing is invisible to us, so the only " +
                        "way to know whether a point is live is to tap it and verify the result."
                else -> "See nodes / frame_age_ms."
            })
            return ok(res)
        }

        if (path == "/gui/longpress" && method == Method.POST) {
            val b = readJson(session)
            val x = b.getInt("x")
            val y = b.getInt("y")
            val dur = b.optLong("duration_ms", 600L)
            return ok(JSONObject().put("ok", requireA11y().longPress(x, y, dur)).put("long_pressed", JSONArray(listOf(x, y))))
        }

        if (path == "/gui/swipe" && method == Method.POST) {
            val b = readJson(session)
            val okSw = requireA11y().swipe(
                b.getInt("x1"), b.getInt("y1"),
                b.getInt("x2"), b.getInt("y2"),
                b.optLong("duration_ms", 280L)
            )
            return ok(JSONObject().put("ok", okSw))
        }

        if (path == "/gui/pinch" && method == Method.POST) {
            val b = readJson(session)
            val a11y = requireA11y()
            val (w, h) = a11y.screenSize()
            val okPinch = a11y.pinch(
                b.optInt("cx", w / 2),
                b.optInt("cy", h / 2),
                b.optInt("start_span", 220),
                b.optInt("end_span", 650),
                b.optLong("duration_ms", 350L)
            )
            return ok(JSONObject().put("ok", okPinch))
        }

        if (path == "/gui/scroll" && method == Method.POST) {
            val b = readJson(session)
            return ok(requireA11y().scrollScreen(b.optInt("dy", -2)))
        }

        if (path == "/gui/type" && method == Method.POST) {
            val b = readJson(session)
            return ok(
                requireA11y().uiSetText(
                    value = b.optString("text", ""),
                    append = b.optBoolean("append", false),
                    submit = b.optBoolean("submit", false)
                )
            )
        }

        if (path == "/gui/keys" && method == Method.POST) {
            val b = readJson(session)
            val combo = b.optString("combo", b.optString("action", "back"))
            val okAct = requireA11y().triggerGlobalAction(combo)
            return ok(JSONObject().put("ok", okAct).put("action", combo))
        }

        if ((path == "/gui/open" || path == "/apps/launch") && method == Method.POST) {
            val b = readJson(session)
            val target = b.optString("target", b.optString("package", ""))
            if (target.isBlank()) throw IllegalArgumentException("Provide target or package")
            return ok(PhoneController.openTarget(context, target))
        }

        if (path == "/gui/batch" && method == Method.POST) {
            return ok(runBatch(readJson(session)))
        }

        // ==============================================================
        // 5. NOTIFICATIONS (/notifications, /notifications/act, /notifications/dismiss)
        // ==============================================================
        if (path == "/notifications" && method == Method.GET) {
            val hist = q(session, "history") != "false"
            return ok(requireNotifs().listNotificationsJson(hist))
        }

        if (path == "/notifications/act" && method == Method.POST) {
            val b = readJson(session)
            return ok(
                requireNotifs().actOnNotification(
                    query = b.optString("query", b.optString("key", "")),
                    actionLabel = b.optString("action", "").ifEmpty { null },
                    replyText = b.optString("reply", "").ifEmpty { null }
                )
            )
        }

        if (path == "/notifications/dismiss" && method == Method.POST) {
            val b = readJson(session)
            return ok(
                requireNotifs().dismissNotifications(
                    key = b.optString("key", b.optString("query", "")).ifEmpty { null },
                    all = b.optBoolean("all", false)
                )
            )
        }

        // ==============================================================
        // 6. APPS & INTENTS (/apps, /apps/intent, /apps/install)
        // ==============================================================
        if (path == "/apps" && method == Method.GET) {
            val userOnly = q(session, "user_only") == "true" || q(session, "user_only") == "1"
            return ok(PhoneController.listApps(context, q(session, "query"), userOnly))
        }

        if (path == "/apps/intent" && method == Method.POST) {
            return ok(PhoneController.sendCustomIntent(context, readJson(session)))
        }

        if (path == "/apps/install" && method == Method.POST) {
            val b = readJson(session)
            val apkPath = b.getString("path")
            val res = PhoneController.installApk(context, apkPath)

            // An install intent launching is NOT an install. Observed: after five clean
            // silent installs, the sixth reached Google Play Protect, which replaced the
            // installer with its own dialog. /apps/install still returned ok:true and the
            // version never changed, so an agent would conclude success and move on.
            // Look at the actual screen when we are asked to, and say plainly who has
            // control of the dialog.
            if (b.optBoolean("verify", true)) {
                try {
                    Thread.sleep(b.optLong("wait_ms", 1800L))
                    val g = BridgeAccessibilityService.instance
                    val root = g?.rootInActiveWindow
                    val pkg = root?.packageName?.toString() ?: ""
                    val texts = ArrayList<String>()
                    fun collect(n: android.view.accessibility.AccessibilityNodeInfo, d: Int) {
                        if (d > 25) return
                        n.text?.toString()?.takeIf { it.isNotBlank() }?.let { texts.add(it) }
                        for (i in 0 until n.childCount) n.getChild(i)?.let { collect(it, d + 1) }
                    }
                    root?.let { collect(it, 0) }
                    res.put("dialog_package", pkg)
                    res.put("dialog_texts", JSONArray(texts.take(8)))
                    val blockedBy = when {
                        pkg.contains("vending") -> "play_protect"
                        pkg.contains("packageinstaller") -> "package_installer"
                        pkg == "com.cid0980.connectwin" -> "none"
                        pkg.isEmpty() -> "unknown"
                        else -> pkg
                    }
                    res.put("blocked_by", blockedBy)
                    // Play Protect offers only "Scan app" / "Don't install app", neither of
                    // which installs. There is no automation path through it, so say so
                    // rather than letting the agent tap buttons that cannot work.
                    if (blockedBy == "play_protect") {
                        res.put("ok", false)
                        res.put(
                            "hint",
                            "Google Play Protect intercepted the install. It offers only " +
                                "'Scan app' and 'Don't install app' - scanning reports the app " +
                                "as suspicious and still does not install it. A human must " +
                                "temporarily disable Play Protect (Play Store -> profile -> " +
                                "Play Protect -> settings), or the app must be signed by a " +
                                "key Play recognises. No tap sequence can bypass this."
                        )
                    }
                } catch (t: Throwable) {
                    res.put("verify_error", t.javaClass.simpleName)
                }
            }
            return ok(res)
        }

        // ==============================================================
        // 7. FILES & STORAGE (/list, /read, /files/*)
        // ==============================================================
        if (path == "/list" && method == Method.GET) {
            return ok(PhoneController.listDirectory(context, q(session, "path")))
        }

        if (path == "/read" && method == Method.GET) {
            val p = q(session, "path") ?: throw IllegalArgumentException("Missing path query param")
            return ok(PhoneController.readFileText(context, p))
        }

        if (path == "/files/download" && method == Method.GET) {
            val p = q(session, "path") ?: throw IllegalArgumentException("Missing path query param")
            val f = PhoneController.resolvePath(context, p)
            if (!f.exists() || !f.isFile) {
                return err(Response.Status.NOT_FOUND, "file not found: ${f.absolutePath}")
            }
            val resp = newFixedLengthResponse(
                Response.Status.OK,
                "application/octet-stream",
                FileInputStream(f),
                f.length()
            )
            resp.addHeader("Content-Disposition", "attachment; filename=\"${f.name}\"")
            return resp
        }

        if (path == "/files/write" && method == Method.POST) {
            val b = readJson(session)
            return ok(
                PhoneController.writeFile(
                    context,
                    rawPath = b.getString("path"),
                    content = if (b.has("content")) b.optString("content") else null,
                    b64 = b.optString("b64", "").ifEmpty { null },
                    append = b.optBoolean("append", false)
                )
            )
        }

        if (path == "/files/upload" && method == Method.POST) {
            val files = readBodyFiles(session)
            val destParam = q(session, "path") ?: throw IllegalArgumentException("Missing form/query field 'path'")
            val tmpFilePath = files["file"] ?: files.values.firstOrNull()
                ?: throw IllegalArgumentException("Missing uploaded 'file'")
            val tmpFile = File(tmpFilePath)
            val destFile = PhoneController.resolvePath(context, destParam)
            destFile.parentFile?.mkdirs()
            // Copy via a .part file and rename, so a destination path never exists in a
            // half-written state. An APK that is present but truncated is worse than an
            // absent one: the installer reports a parsing error and the cause looks like
            // signing or ABI when it was really an interrupted transfer.
            val part = File(destFile.absolutePath + ".part")
            runCatching { tmpFile.copyTo(part, overwrite = true) }
                .getOrElse {
                    part.delete()
                    return ok(JSONObject().put("ok", false)
                        .put("error", "write failed: ${it.javaClass.simpleName}")
                        .put("hint", "Tunnel or storage interrupted the transfer; nothing was overwritten."))
                }
            if (!part.renameTo(destFile)) {
                part.copyTo(destFile, overwrite = true)
                part.delete()
            }
            val size = destFile.length()
            val expected = q(session, "size")?.toLongOrNull()
            return ok(JSONObject().put("ok", true)
                .put("saved_to", destFile.absolutePath)
                .put("bytes", size)
                .put("size_matches", if (expected != null) size == expected else JSONObject.NULL))
        }

        // Pull a file from ANY https URL, server-side, instead of pushing it through the
        // tunnel as a request body.
        //
        // Why this exists: a 19 MB /files/upload POST killed the Cloudflare tunnel mid-body
        // and took the bridge offline completely - five retries over 40 s all returned 530,
        // needing a manual restart on the phone. Uploading is the single most fragile thing
        // this bridge does, and it is the one step that cannot be retried cheaply because it
        // has to happen last (installing kills the bridge).
        //
        // A URL fetch is small in both directions and, crucially, resumable: if the transfer
        // fails, the phone retries against a public host by itself with no tunnel traffic.
        if (path == "/files/fetch" && method == Method.POST) {
            val b = readJson(session)
            val url = b.getString("url")
            val destParam = b.getString("path")
            if (!url.startsWith("https://")) {
                throw IllegalArgumentException("url must be https://")
            }
            val dest = PhoneController.resolvePath(context, destParam)
            dest.parentFile?.mkdirs()
            val tmp = File(dest.absolutePath + ".part")
            var total = 0L
            val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            try {
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 20_000
                conn.readTimeout = 60_000
                conn.setRequestProperty("User-Agent", "Connect-win")
                val code = conn.responseCode
                if (code !in 200..299) {
                    return ok(JSONObject().put("ok", false).put("http", code)
                        .put("error", "remote returned $code"))
                }
                val expected = conn.contentLengthLong
                conn.inputStream.use { input ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            total += n
                        }
                    }
                }
                // Truncated transfers are the failure mode that matters: a short file still
                // looks like a successful download, and would later install as a corrupt APK.
                if (expected > 0 && total != expected) {
                    tmp.delete()
                    return ok(JSONObject().put("ok", false).put("bytes", total)
                        .put("expected", expected).put("error", "truncated transfer"))
                }
                if (!tmp.renameTo(dest)) {
                    tmp.copyTo(dest, overwrite = true)
                    tmp.delete()
                }
                return ok(JSONObject().put("ok", true).put("saved_to", dest.absolutePath)
                    .put("bytes", dest.length()).put("verified_size", expected > 0))
            } finally {
                conn.disconnect()
            }
        }

        if (path == "/files/delete" && method == Method.POST) {
            val b = readJson(session)
            return ok(PhoneController.deleteFile(context, b.getString("path")))
        }

        // ==============================================================
        // 8. PHONE HARDWARE, SENSORS & COMMS (/phone/*)
        // ==============================================================
        if (path == "/phone/clipboard" && method == Method.GET) {
            return ok(PhoneController.getClipboard(context))
        }

        if (path == "/phone/clipboard" && method == Method.POST) {
            val b = readJson(session)
            return ok(PhoneController.setClipboard(context, b.optString("text", "")))
        }

        if (path == "/phone/wake" && method == Method.POST) {
            val b = readJson(session)
            return ok(PhoneController.wakeScreen(context, b.optBoolean("swipe_up", true)))
        }

        if (path == "/phone/torch" && method == Method.POST) {
            val b = readJson(session)
            return ok(PhoneController.setTorch(context, b.optBoolean("on", true)))
        }

        if (path == "/phone/volume" && method == Method.POST) {
            val b = readJson(session)
            return ok(
                PhoneController.setVolume(
                    context,
                    streamName = b.optString("stream", "music"),
                    level = if (b.has("level")) b.optInt("level") else null,
                    pct = if (b.has("pct")) b.optInt("pct") else null
                )
            )
        }

        if (path == "/phone/brightness" && method == Method.POST) {
            val b = readJson(session)
            return ok(PhoneController.setBrightness(context, b.getInt("value")))
        }

        if (path == "/phone/media" && method == Method.POST) {
            val b = readJson(session)
            return ok(PhoneController.mediaControl(context, b.optString("command", "play_pause")))
        }

        // Explicit end-of-task notification: works without the Arena page being visible.
        // The existing bridge authentication applies; no chat content is accepted or stored.
        if (path == "/phone/notify-complete" && method == Method.POST) {
            CompanionSignals.complete(SystemClock.elapsedRealtime())
            val enabled = ArenaCompletionMonitor.enabled(context)
            val posted = enabled && ArenaCompletionMonitor.notify(context, direct = true)
            return ok(JSONObject().put("ok", posted).put("posted", posted)
                .put("reason", if (posted) "posted" else if (!enabled) "feature_disabled" else "notifications_disabled_or_post_failed")
                .put("note", "Sound depends on Android channel, volume and Do Not Disturb settings."))
        }

        if (path == "/phone/vibrate" && method == Method.POST) {
            val b = readJson(session)
            return ok(PhoneController.vibrate(context, b.optLong("ms", 250L)))
        }

        if (path == "/phone/tts" && method == Method.POST) {
            val b = readJson(session)
            return ok(PhoneController.speakTts(context, b.getString("text")))
        }

        if (path == "/phone/location" && method == Method.GET) {
            val timeout = q(session, "timeout_ms")?.toLongOrNull() ?: 4000L
            return ok(PhoneController.getLocation(context, timeout))
        }

        if (path == "/phone/camera" && method == Method.POST) {
            val b = readJson(session)
            return ok(
                PhoneController.capturePhoto(
                    context,
                    facing = b.optString("facing", "back"),
                    savePath = b.optString("save_path", "").ifEmpty { null }
                )
            )
        }

        if (path == "/phone/sms" && method == Method.GET) {
            val lim = q(session, "limit")?.toIntOrNull() ?: 20
            return ok(PhoneController.readSms(context, lim, q(session, "query")))
        }

        if (path == "/phone/sms" && method == Method.POST) {
            val b = readJson(session)
            return ok(PhoneController.sendSms(context, b.getString("to"), b.getString("message")))
        }

        if (path == "/phone/contacts" && method == Method.GET) {
            val lim = q(session, "limit")?.toIntOrNull() ?: 50
            return ok(PhoneController.searchContacts(context, q(session, "query"), lim))
        }

        if (path == "/phone/calls" && method == Method.GET) {
            val lim = q(session, "limit")?.toIntOrNull() ?: 25
            return ok(PhoneController.readCallLog(context, lim))
        }

        if (path == "/phone/call" && method == Method.POST) {
            val b = readJson(session)
            return ok(PhoneController.makeCall(context, b.getString("number"), b.optBoolean("direct", true)))
        }

        // ==============================================================
        // 9. SHELL & BACKGROUND JOBS (/run, /jobs/*)
        // ==============================================================
        if ((path == "/run" || path == "/shell/run") && method == Method.POST) {
            val b = readJson(session)
            val cmd = b.getString("command")
            val warn = PhoneController.checkBlastGuard(cmd)
            if (warn != null && !b.optBoolean("force", false)) {
                return err(Response.Status.CONFLICT, warn)
            }
            val res = PhoneController.runCommand(
                context,
                command = cmd,
                cwd = b.optString("cwd", "").ifEmpty { null },
                timeoutSec = b.optLong("timeout", 35L)
            )
            // Keep /shell/run output alias compatible with agent_bridge
            if (path == "/shell/run") {
                res.put("output", res.optString("result", ""))
            }
            return ok(res)
        }

        if (path == "/jobs/start" && method == Method.POST) {
            val b = readJson(session)
            val cmd = b.getString("command")
            val warn = PhoneController.checkBlastGuard(cmd)
            if (warn != null && !b.optBoolean("force", false)) {
                return err(Response.Status.CONFLICT, warn)
            }
            return ok(PhoneController.startJob(context, cmd, b.optString("cwd", "").ifEmpty { null }))
        }

        if (path == "/jobs" && method == Method.GET) {
            return ok(PhoneController.listJobs())
        }

        if (path.startsWith("/jobs/") && path.endsWith("/kill") && method == Method.POST) {
            val jid = path.removePrefix("/jobs/").removeSuffix("/kill")
            return ok(PhoneController.killJob(jid))
        }

        if (path.startsWith("/jobs/") && method == Method.GET) {
            val jid = path.removePrefix("/jobs/")
            val offset = q(session, "offset")?.toLongOrNull() ?: 0L
            return ok(PhoneController.pollJob(jid, offset))
        }

        // ==============================================================
        // 10. REALTIME: continuous touch, fast capture, on-device reflexes
        // ==============================================================
        if (path == "/gui/touch" && method == Method.POST) {
            val b = readJson(session)
            val a11y = requireA11y()
            val action = b.optString("action", "state")
            val pointer = b.optInt("pointer", 0)
            when (action) {
                "down" -> a11y.touchDown(pointer, b.getInt("x"), b.getInt("y"))
                "move" -> a11y.touchMove(pointer, b.getInt("x"), b.getInt("y"))
                "up" -> a11y.touchUp(pointer)
                "press" -> a11y.touchPress(pointer, b.getInt("x"), b.getInt("y"), b.optLong("hold_ms", 80L))
                "cancel" -> a11y.touchCancelAll()
                "tick" -> a11y.setTouchTickMs(b.optLong("tick_ms", 16L))
                "state" -> {}
                else -> throw IllegalArgumentException("unknown touch action: $action")
            }
            return ok(a11y.touchState().put("action", action))
        }

        if (path == "/bench/ping" && method == Method.GET) {
            return ok(JSONObject().put("ok", true).put("t", System.currentTimeMillis()))
        }

        // Latency percentiles for the realtime stack. This is the number that decides
        // whether a real-time game is playable: dispatch->seen is the time from
        // "gesture accepted" to "a frame shows a visible difference".
        //   POST /bench/latency/reset  clear samples
        //   GET  /bench/latency        read percentiles
        if (path == "/bench/latency/reset" && method == Method.POST) {
            com.cid0980.connectwin.realtime.LatencyStats.reset()
            return ok(JSONObject().put("ok", true).put("reset", true))
        }

        if (path == "/bench/latency" && method == Method.GET) {
            val rep = com.cid0980.connectwin.realtime.LatencyStats.report()
            val capture = ScreenCaptureService.isRunning()
            val seqBefore = ScreenCaptureService.frameStore.seq
            val t0 = android.os.SystemClock.elapsedRealtime()
            // Window for the fps probe; short enough not to block the client badly.
            val probeMs = (q(session, "probe_ms")?.toLongOrNull() ?: 500L).coerceIn(100L, 5000L)
            if (capture) {
                Thread.sleep(probeMs)
            }
            val elapsed = android.os.SystemClock.elapsedRealtime() - t0
            val frames = ScreenCaptureService.frameStore.seq - seqBefore
            val fps = if (elapsed > 0) frames * 1000.0 / elapsed else 0.0
            return ok(JSONObject().apply {
                put("ok", true)
                put("capture_running", capture)
                put("source", if (capture) "mediaprojection" else "accessibility")
                put("capture_to_publish_ms", rep.captureToPublish.toJson())
                put("dispatch_to_seen_ms", rep.inputLatency.toJson())
                put("compared_frames", rep.comparedFrames)
                put("timed_out_inputs", rep.timedOutInputs)
                put("pending", rep.pending)
                put("probe_ms", elapsed)
                put("frames_in_probe", frames)
                put("fps", Math.round(fps * 10.0) / 10.0)
                if (!capture) put(
                    "note",
                    "fast capture is off: latencies will be empty and accuracy is " +
                        "limited to accessibility screenshots (~450-550 ms per frame)"
                )
            })
        }

        if (path == "/capture/status" && method == Method.GET) {
            return ok(captureStatusJson())
        }

        if (path == "/capture/wanted" && method == Method.POST) {
            val b = readJson(session)
            val want = b.optBoolean("wanted", true)
            BridgeState.captureWanted = want
            return ok(JSONObject().put("ok", true).put("wanted", want))
        }

        if (path == "/capture/start" && method == Method.POST) {
            return ok(JSONObject().put("ok", ScreenCaptureService.isRunning())
                .put("running", ScreenCaptureService.isRunning())
                .put("note", "MediaProjection needs one-time on-device consent. Tap 'Enable fast capture' in the Connect-win app."))
        }

        // Runtime fps control. Genshin-class reflexes are evaluated once per published
        // frame, so the published rate IS the reflex rate; it has to be adjustable
        // without a service restart.
        if (path == "/capture/fps" && method == Method.POST) {
            val srvc = ScreenCaptureService.instance
                ?: return ok(JSONObject().put("ok", false).put("error", "capture_not_running"))
            val b = readJson(session)
            if (b.has("fps")) return ok(srvc.setFps(b.getInt("fps")))
            return ok(JSONObject().put("ok", true).put("fps", srvc.currentFps()))
        }

        // Runtime capture-width control, recreates the virtual display. Used to find out
        // whether producer-side scaling is what starves the pipeline in 3D games.
        if (path == "/capture/width" && method == Method.POST) {
            val srvc = ScreenCaptureService.instance
                ?: return ok(JSONObject().put("ok", false).put("error", "capture_not_running"))
            val b = readJson(session)
            if (b.has("max_width")) return ok(srvc.setCaptureWidth(b.getInt("max_width")))
            return ok(JSONObject().put("ok", true).put("max_width", srvc.currentWidth()))
        }

        // Restart the virtual display without losing the MediaProjection grant. Useful
        // when the pipeline stalls (seq frozen) but consent is still held.
        if (path == "/capture/restart" && method == Method.POST) {
            val srvc = ScreenCaptureService.instance
            if (srvc == null) {
                return ok(JSONObject().put("ok", false)
                    .put("error", "capture_not_running")
                    .put("hint", "Consent cannot be re-granted remotely; tap 'Enable fast capture' in the app."))
            }
            val r = srvc.restartDisplay()
            return ok(r.put("was_wanted", BridgeState.captureWanted))
        }

        if (path == "/capture/stop" && method == Method.POST) {
            BridgeState.captureWanted = false
            ScreenCaptureService.stop(context)
            return ok(JSONObject().put("ok", true).put("running", false))
        }

        if (path == "/capture/frame" && method == Method.GET) {
            // The fastest way to see the screen: raw JPEG bytes, frame info in
            // headers, and 304 + X-Unchanged when the caller already has this frame
            // (pass since_seq=<X-Frame-Seq from last time> or If-None-Match: <ETag>).
            val maxW = q(session, "max_width")?.toIntOrNull() ?: DEFAULT_SHOT_WIDTH
            val qual = q(session, "quality")?.toIntOrNull() ?: DEFAULT_SHOT_QUALITY
            val region = q(session, "region")
            val fmt = (q(session, "format") ?: "jpg").lowercase()
            val key = frameKey(maxW, qual, FrameMath.parseRegion(region), fmt == "png")
            if (callerHasFrame(session, sinceSeq(session), key)) return unchangedResponse(key)
            return imageResponse(grabFrame(maxW, qual, region, fmt, q(session, "fresh") == "true"))
        }

        if (path == "/capture/pixel" && method == Method.GET) {
            val nx = q(session, "x")?.toDoubleOrNull() ?: 0.5
            val ny = q(session, "y")?.toDoubleOrNull() ?: 0.5
            val normalized = q(session, "normalized") != "false"
            val pixel = ScreenCaptureService.frameStore.use { bmp ->
                val px = (if (normalized) nx * bmp.width else nx).toInt().coerceIn(0, bmp.width - 1)
                val py = (if (normalized) ny * bmp.height else ny).toInt().coerceIn(0, bmp.height - 1)
                bmp.getPixel(px, py)
            }
            return ok(JSONObject().apply {
                put("ok", pixel != null)
                if (pixel != null) {
                    put("r", Color.red(pixel)); put("g", Color.green(pixel)); put("b", Color.blue(pixel))
                    put("hex", String.format("#%06X", 0xFFFFFF and pixel))
                } else put("error", "no frame — enable fast capture first")
            })
        }

        if (path == "/capture/find_color" && method == Method.POST) {
            val b = readJson(session)
            val target = parseColorArg(b.opt("color"))
                ?: throw IllegalArgumentException("provide color as #RRGGBB or [r,g,b]")
            val tol = b.optInt("tolerance", 24).coerceIn(0, 255)
            val found = ScreenCaptureService.frameStore.use { bmp ->
                val stride = (bmp.width / 160).coerceAtLeast(1)
                var minX = Int.MAX_VALUE; var minY = Int.MAX_VALUE; var maxX = -1; var maxY = -1
                var count = 0; var sx = 0L; var sy = 0L
                var yy = 0
                while (yy < bmp.height) {
                    var xx = 0
                    while (xx < bmp.width) {
                        val p = bmp.getPixel(xx, yy)
                        if (kotlin.math.abs(Color.red(p) - Color.red(target)) <= tol &&
                            kotlin.math.abs(Color.green(p) - Color.green(target)) <= tol &&
                            kotlin.math.abs(Color.blue(p) - Color.blue(target)) <= tol) {
                            count++; sx += xx; sy += yy
                            if (xx < minX) minX = xx; if (xx > maxX) maxX = xx
                            if (yy < minY) minY = yy; if (yy > maxY) maxY = yy
                        }
                        xx += stride
                    }
                    yy += stride
                }
                JSONObject().apply {
                    put("matches", count)
                    if (count > 0) {
                        put("centroid", JSONArray(listOf(sx / count, sy / count)))
                        put("bbox", JSONArray(listOf(minX, minY, maxX, maxY)))
                        put("centroid_normalized", JSONArray(listOf(
                            (sx / count).toDouble() / bmp.width, (sy / count).toDouble() / bmp.height)))
                    }
                }
            }
            return ok((found ?: JSONObject().put("matches", 0)).put("ok", true))
        }

        // Panic release: lift every pointer unconditionally. If an agent ever loses
        // control, this is the one call that returns the phone to a safe state, so it
        // must not depend on rules, capture, or anything else being healthy.
        if (path == "/reflex/release_all" && method == Method.POST) {
            com.cid0980.connectwin.realtime.ReflexEngine.releaseAllPointers()
            return ok(JSONObject().put("ok", true).put("released", "all_pointers"))
        }

        if (path == "/reflex/rules" && method == Method.GET) {
            return ok(ReflexEngine.listJson())
        }
        if (path == "/reflex/rules" && method == Method.POST) {
            return ok(ReflexEngine.addRule(readJson(session)))
        }
        if (path == "/reflex/delete" && method == Method.POST) {
            val b = readJson(session)
            return ok(JSONObject().put("ok", ReflexEngine.removeRule(b.optString("id"))))
        }
        if (path == "/reflex/clear" && method == Method.POST) {
            ReflexEngine.clear()
            return ok(JSONObject().put("ok", true))
        }
        if (path == "/reflex/enable" && method == Method.POST) {
            val b = readJson(session)
            ReflexEngine.setEnabled(b.optBoolean("enabled", true))
            return ok(JSONObject().put("ok", true).put("enabled", ReflexEngine.enabled))
        }

        return err(Response.Status.NOT_FOUND, "Unknown endpoint: $method $path")
    }

    private fun parseColorArg(v: Any?): Int? = when (v) {
        is String -> runCatching { Color.parseColor(if (v.startsWith("#")) v else "#$v") }.getOrNull()
        is JSONArray -> if (v.length() >= 3) Color.rgb(v.optInt(0), v.optInt(1), v.optInt(2)) else null
        is Int -> v
        else -> null
    }
}
