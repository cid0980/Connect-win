package com.cid0980.connectwin.realtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.cid0980.connectwin.BridgeState
import com.cid0980.connectwin.MainActivity

/**
 * High-frame-rate screen capture via MediaProjection (one-time user consent).
 *
 * AccessibilityService.takeScreenshot is rate-limited (~3 fps). MediaProjection +
 * VirtualDisplay + ImageReader delivers frames at the display's update cadence with
 * no per-frame popup, which is what makes fast game perception possible. The latest
 * frame is kept in [frameStore]; on-device reflexes and binary streaming read it
 * without any network round-trip.
 */
class ScreenCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.cid0980.connectwin.capture.START"
        const val ACTION_STOP = "com.cid0980.connectwin.capture.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_MAX_WIDTH = "max_width"
        const val EXTRA_FPS = "fps"

        private const val CHANNEL_ID = "connect_win_capture"
        private const val NOTIF_ID = 8766

        @Volatile var instance: ScreenCaptureService? = null; private set
        val frameStore = FrameStore()

        // --- capture diagnostics -------------------------------------------------
        // These exist because "seq is not climbing" has several very different causes
        // (no frames arriving, frames arriving but throttled, frames arriving but the
        // bitmap conversion failing) and without counters they are indistinguishable
        // from the outside. Observed on-device: seq froze at 321 with frame_age_ms
        // climbing, while capture reported running = true.
        private val imageAvailableCount = java.util.concurrent.atomic.AtomicLong(0)
        private val acquiredCount = java.util.concurrent.atomic.AtomicLong(0)
        private val throttleSkipCount = java.util.concurrent.atomic.AtomicLong(0)
        private val convertFailCount = java.util.concurrent.atomic.AtomicLong(0)
        private val publishCount = java.util.concurrent.atomic.AtomicLong(0)
        private val exceptionCount = java.util.concurrent.atomic.AtomicLong(0)
        private val autoHealCount = java.util.concurrent.atomic.AtomicLong(0)
        private const val STALL_MS = 2500L
        private const val HEAL_COOLDOWN_MS = 5000L
        private val startedAtMs = android.os.SystemClock.elapsedRealtime()

        /** Snapshot for /capture/status. Resets nothing; counters are monotonic. */
        fun diagnostics(): org.json.JSONObject = org.json.JSONObject().apply {
            put("image_available", imageAvailableCount.get())
            put("acquired", acquiredCount.get())
            put("throttle_skipped", throttleSkipCount.get())
            put("convert_failed", convertFailCount.get())
            put("published", publishCount.get())
            put("exceptions", exceptionCount.get())
            put("auto_heals", autoHealCount.get())
            // Verdict, in plain words. Thresholds matter here: an earlier version
            // called 13 skipped frames out of 98 "most are dropped", which pointed at
            // the fps cap when the real issue was that the display was only delivering
            // 0.6 frames/s. Distinguish "the source is slow" from "we are dropping".
            val img = imageAvailableCount.get()
            val acq = acquiredCount.get()
            val thr = throttleSkipCount.get()
            val conv = convertFailCount.get()
            val pub = publishCount.get()
            val observableSeconds = (android.os.SystemClock.elapsedRealtime() - startedAtMs) / 1000.0
            val imgRate = if (observableSeconds > 0) img / observableSeconds else 0.0
            put("source_fps", Math.round(imgRate * 10.0) / 10.0)
            put(
                "verdict",
                when {
                    img == 0L ->
                        "no_frames_from_display — the virtual display is not producing " +
                            "frames at all (re-grant MediaProjection consent)"
                    acq == 0L ->
                        "acquire_failing — listener fires but buffers are not being acquired"
                    conv > 0L && conv >= acq ->
                        "conversion_failing — every acquired frame fails to convert"
                    // Below ~5 fps the display is the limit; the fps cap cannot be blamed.
                    imgRate < 5.0 ->
                        "slow_source — display is delivering only " +
                            "${Math.round(imgRate * 10.0) / 10.0} fps. Either the screen is " +
                            "static (normal: MediaProjection sends nothing when nothing " +
                            "changes) or the pipeline has stalled — try POST /capture/restart"
                    thr > 0L && thr * 3 > acq ->
                        "throttled — over a third of arriving frames are dropped by the " +
                            "fps cap; raise fps if the app can sustain it"
                    pub > 0L -> "publishing"
                    else -> "idle"
                }
            )
        }

        fun isRunning(): Boolean = instance != null

        fun start(ctx: Context, resultCode: Int, data: Intent, maxWidth: Int, fps: Int) {
            val i = Intent(ctx, ScreenCaptureService::class.java).setAction(ACTION_START)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, data)
                .putExtra(EXTRA_MAX_WIDTH, maxWidth)
                .putExtra(EXTRA_FPS, fps)
            ctx.startForegroundService(i)
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, ScreenCaptureService::class.java).setAction(ACTION_STOP))
        }
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    @Volatile private var maxWidth = 720
    @Volatile private var fps = 30
    private var lastFrameAt = 0L
    private var vdWidth = 0
    private var vdHeight = 0
    private var lastHealAt = 0L
    private var displayListener: DisplayManager.DisplayListener? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopCapture()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCapture()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data = intent?.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        maxWidth = intent?.getIntExtra(EXTRA_MAX_WIDTH, 720) ?: 720
        fps = intent?.getIntExtra(EXTRA_FPS, 30) ?: 30

        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        if (resultCode == 0 || data == null) {
            BridgeState.log("Capture: missing MediaProjection consent")
            stopSelf()
            return START_NOT_STICKY
        }

        startCapture(resultCode, data)
        return START_NOT_STICKY
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        stopCapture()
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mpm.getMediaProjection(resultCode, data)
        if (proj == null) {
            BridgeState.log("Capture: getMediaProjection returned null")
            stopSelf()
            return
        }
        projection = proj
        proj.registerCallback(projectionCallback, null)

        thread = HandlerThread("cw-capture").apply { start() }
        handler = Handler(thread!!.looper)

        onCaptureThread { attachSurface(forceNewReader = false) }
        registerRotationListener()
        handler?.postDelayed(stallWatchdog, 1000L)
        instance = this
        BridgeState.captureWanted = true
        BridgeState.log("Capture: MediaProjection live (max_width=$maxWidth, fps=$fps)")
    }

    private fun realSize(): Point {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val p = Point()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealSize(p)
        return p
    }

    /**
     * One listener for every ImageReader we ever attach. Runs on the capture thread.
     */
    private val imageListener = ImageReader.OnImageAvailableListener { ir ->
        // FIX (frame-rate bug): the fps throttle MUST NOT return from inside the
        // try block. Doing so skipped the `finally { img.close() }`, leaking an
        // ImageReader buffer per dropped frame. Once all slots (maxImages=2) were
        // held, acquireLatestImage() returned null forever, so frameStore stopped
        // publishing (~1.3 fps measured on-device instead of the configured 30).
        // Now we always acquire and always close; throttling is a no-op decision
        // that still releases the buffer.
        imageAvailableCount.incrementAndGet()
        val img = try {
            ir.acquireLatestImage()
        } catch (t: Throwable) {
            exceptionCount.incrementAndGet()
            null
        } ?: return@OnImageAvailableListener
        acquiredCount.incrementAndGet()
        // `run` gives the block a name we can return from, which is what the
        // original bug needed: `try` in Kotlin is not a lambda, so you cannot
        // `return@try` to skip work while still running `finally`. Escaping the
        // throttle must not skip img.close().
        try {
            run throttled@{
                val now = SystemClock.elapsedRealtime()
                val minInterval = if (fps > 0) 1000L / fps else 0L
                if (now - lastFrameAt < minInterval) {
                    throttleSkipCount.incrementAndGet()
                    return@throttled
                }
                lastFrameAt = now
                val bmp = imageToBitmap(img) ?: run {
                    convertFailCount.incrementAndGet()
                    return@throttled
                }
                frameStore.publish(bmp)
                publishCount.incrementAndGet()
                val publishedAt = SystemClock.elapsedRealtime()
                // Instrumentation: capture->publish cost, and resolution of any
                // pending dispatch->seen measurements against this new frame.
                LatencyStats.onPublished(now, publishedAt)
                if (LatencyStats.pendingCount() > 0) {
                    LatencyStats.signature(bmp)?.let { sig ->
                        LatencyStats.onFrameSignature(
                            sig, bmp.width, bmp.height, publishedAt
                        )
                    }
                }
                ReflexEngine.onFrame()
            }
        } catch (t: Throwable) {
            exceptionCount.incrementAndGet()
            BridgeState.log("Capture frame error: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            img.close()
        }
    }

    private fun targetSize(): Triple<Int, Int, Int> {
        val real = realSize()
        val scale = if (maxWidth in 1 until real.x) maxWidth.toFloat() / real.x else 1f
        val w = (real.x * scale).toInt().coerceAtLeast(2)
        val h = (real.y * scale).toInt().coerceAtLeast(2)
        val dpi = (resources.displayMetrics.densityDpi * scale).toInt().coerceAtLeast(1)
        return Triple(w, h, dpi)
    }

    private fun newReader(w: Int, h: Int): ImageReader =
        // 4 buffers: headroom so a slow consumer can't starve the producer
        ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 4).apply {
            setOnImageAvailableListener(imageListener, handler)
        }

    /**
     * Attach (or re-attach) the capture surface. Must run on the capture thread.
     *
     * There is exactly ONE VirtualDisplay per MediaProjection grant. Android 14+
     * refuses a second createVirtualDisplay() on the same projection, and the old
     * code called it again on every rotation, width change and /capture/restart
     * (without releasing the first), which is how capture could silently die and
     * fall back to the slow ~3 fps accessibility screenshots. Now:
     *  - first call creates the display,
     *  - a size change resizes it in place,
     *  - a restart swaps in a fresh ImageReader surface (what recovered the
     *    measured stall) while keeping the same display and grant.
     */
    private fun attachSurface(forceNewReader: Boolean) {
        val proj = projection ?: return
        val (w, h, dpi) = targetSize()
        val vd = virtualDisplay
        if (vd == null) {
            val reader = newReader(w, h)
            imageReader = reader
            virtualDisplay = proj.createVirtualDisplay(
                "cw-capture", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface, null, handler
            )
            vdWidth = w
            vdHeight = h
            return
        }
        val sizeChanged = w != vdWidth || h != vdHeight
        if (!sizeChanged && !forceNewReader) return
        val old = imageReader
        val reader = newReader(w, h)
        vd.surface = null
        if (sizeChanged) vd.resize(w, h, dpi)
        vd.surface = reader.surface
        imageReader = reader
        vdWidth = w
        vdHeight = h
        runCatching { old?.close() }
        BridgeState.log("Capture: surface ${if (sizeChanged) "resized to ${w}x$h" else "renewed"}")
    }

    /** Run [block] on the capture thread and wait for it (bounded). */
    private fun <T> onCaptureThread(block: () -> T): T {
        val h = handler ?: throw IllegalStateException("capture not running")
        if (android.os.Looper.myLooper() == h.looper) return block()
        val latch = java.util.concurrent.CountDownLatch(1)
        var result: Result<T>? = null
        h.post {
            result = runCatching(block)
            latch.countDown()
        }
        if (!latch.await(3, java.util.concurrent.TimeUnit.SECONDS)) {
            throw IllegalStateException("capture thread did not respond")
        }
        return result!!.getOrThrow()
    }

    /**
     * Self-heal the stall measured on-device (frames stop arriving after a while
     * and only a surface renew brings them back). If the screen has visibly
     * changed (accessibility saw a window/content event) but no frame has been
     * published for [STALL_MS], renew the surface. Rate-limited.
     */
    private val stallWatchdog = object : Runnable {
        override fun run() {
            val hnd = handler ?: return
            try {
                val now = SystemClock.elapsedRealtime()
                val lastFrame = frameStore.timestampMs
                val lastUi = com.cid0980.connectwin.BridgeAccessibilityService.lastUiEventAtMs
                val stalled = lastFrame > 0L && now - lastFrame > STALL_MS &&
                    lastUi > lastFrame + 200L && now - lastHealAt > HEAL_COOLDOWN_MS
                if (stalled && virtualDisplay != null) {
                    lastHealAt = now
                    autoHealCount.incrementAndGet()
                    attachSurface(forceNewReader = true)
                    BridgeState.log("Capture: stall detected, surface renewed")
                }
            } catch (t: Throwable) {
                BridgeState.log("Capture: watchdog ${t.javaClass.simpleName}")
            }
            hnd.postDelayed(this, 1000L)
        }
    }

    private fun imageToBitmap(img: android.media.Image): Bitmap? {
        val plane = img.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val width = img.width
        val height = img.height
        val paddedWidth = rowStride / pixelStride
        return try {
            val bmp = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
            buffer.rewind()
            bmp.copyPixelsFromBuffer(buffer)
            if (paddedWidth != width) {
                val cropped = Bitmap.createBitmap(bmp, 0, 0, width, height)
                bmp.recycle()
                cropped
            } else bmp
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * Tear down and recreate the VirtualDisplay + ImageReader while keeping the
     * existing MediaProjection grant. Recovers a stalled pipeline (frames stop
     * arriving, or every buffer fails to convert) without an on-device consent prompt,
     * which is the only part of capture an agent cannot do remotely.
     */
    /**
     * Change the publish rate at runtime. The published fps was fixed at service start,
     * which meant "how fast can this phone actually go?" could not be answered without a
     * restart, and a game that needs 30 fps for reflex evaluation was stuck at whatever
     * was chosen for a menu-based game. Clamped to 1..60.
     */
    /**
     * Change the capture width at runtime, recreating the virtual display.
     *
     * This exists to settle a specific question: Genshin delivered ~1.4 frames/s while a
     * 2D menu game delivered ~8, and the throttle was not the cause. One candidate is that
     * asking the producer for 720 px out of a 2400 px landscape surface forces an expensive
     * scale inside the GPU pipeline, so frames are dropped BEFORE ImageReader sees them. If
     * so, requesting a LARGER width should increase the arrival rate - which is the opposite
     * of the intuitive "smaller is faster" and is worth knowing before optimising anything.
     */
    fun setCaptureWidth(target: Int): org.json.JSONObject {
        val v = target.coerceIn(160, 2400)
        val before = maxWidth
        maxWidth = v
        val r = try { onCaptureThread { attachSurface(forceNewReader = false) }; null } catch (t: Throwable) { t }
        return org.json.JSONObject()
            .put("ok", r == null)
            .put("was", before)
            .put("max_width", v)
            .put("error", r?.let { it.javaClass.simpleName + ": " + it.message })
    }

    fun setFps(target: Int): org.json.JSONObject {
        val v = target.coerceIn(1, 60)
        fps = v
        BridgeState.log("Capture: fps -> $v")
        return org.json.JSONObject().put("ok", true).put("fps", v)
    }

    fun currentFps(): Int = fps

    fun currentWidth(): Int = maxWidth

    fun restartDisplay(): org.json.JSONObject {
        val out = org.json.JSONObject()
        return try {
            onCaptureThread { attachSurface(forceNewReader = true) }
            BridgeState.log("Capture: display restarted")
            out.put("ok", true).put("restarted", true)
        } catch (t: Throwable) {
            BridgeState.log("Capture: restart failed ${t.javaClass.simpleName}")
            out.put("ok", false).put("error", t.javaClass.simpleName + ": " + t.message)
        }
    }

    private fun registerRotationListener() {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                // Fires for many reasons (refresh-rate switches, brightness, our own
                // virtual display). Only the real screen matters, and only when its
                // size actually changed; attachSurface() is a no-op otherwise.
                if (displayId != android.view.Display.DEFAULT_DISPLAY) return
                runCatching { attachSurface(forceNewReader = false) }
                    .onFailure { BridgeState.log("Capture: resize failed ${it.javaClass.simpleName}") }
            }
        }
        dm.registerDisplayListener(listener, handler)
        displayListener = listener
    }

    private fun stopCapture() {
        instance = null
        handler?.removeCallbacks(stallWatchdog)
        vdWidth = 0
        vdHeight = 0
        runCatching { virtualDisplay?.release() }
        runCatching { imageReader?.close() }
        runCatching { projection?.unregisterCallback(projectionCallback) }
        runCatching { projection?.stop() }
        virtualDisplay = null
        imageReader = null
        projection = null
        displayListener?.let {
            runCatching { (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(it) }
        }
        displayListener = null
        thread?.quitSafely()
        thread = null
        handler = null
        frameStore.clear()
    }

    override fun onDestroy() {
        stopCapture()
        super.onDestroy()
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Connect-win screen capture", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun buildNotification(): Notification {
        val openPi = PendingIntent.getActivity(
            this, 10, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            this, 11, Intent(this, ScreenCaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Connect-win fast capture active")
            .setContentText("Streaming screen for realtime control")
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(0, "STOP", stopPi)
            .build()
    }
}
