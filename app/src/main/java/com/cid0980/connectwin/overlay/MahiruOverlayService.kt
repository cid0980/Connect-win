package com.cid0980.connectwin.overlay

import android.app.Notification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.cid0980.connectwin.mahiruLook
import com.cid0980.connectwin.LiveChat
import com.cid0980.connectwin.BridgeState
import com.cid0980.connectwin.CallPause
import com.cid0980.connectwin.overlay.MahiruSpeech.Cue
import android.os.SystemClock
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat

/**
 * Keeps Mahiru floating over everything.
 *
 * This is the Android equivalent of the Windows layered topmost window:
 *   WS_EX_TOPMOST      -> TYPE_APPLICATION_OVERLAY
 *   WS_EX_TRANSPARENT  -> FLAG_NOT_FOCUSABLE (+ touch handled manually for drag)
 *   update loop        -> Handler.postDelayed(TICK_MS)
 *   atexit removal     -> onDestroy() -> removeViewImmediate()
 *
 * It's a foreground service so Android doesn't reap the overlay while the
 * phone idles — the same reason the Windows version is a separate process.
 */
class MahiruOverlayService : Service() {

    companion object {
        // Both callbacks run on the main thread. Do not retain the MotionEvent.
        private var onAppDown: ((MotionEvent) -> Unit)? = null
        fun appDown(event: MotionEvent) { onAppDown?.invoke(event) }

        private const val CHANNEL_ID = "mahiru_overlay"
        private const val NOTIF_ID = 4011

        const val ACTION_SHOW = "com.cid0980.connectwin.SHOW_MAHIRU"
        const val ACTION_HIDE = "com.cid0980.connectwin.HIDE_MAHIRU"

        /** True while the overlay view is attached; drives the toggle button. */
        @Volatile var isRunning: Boolean = false

        fun start(ctx: Context, size: Float = 0f, chat: Boolean = false) {
            val i = Intent(ctx, MahiruOverlayService::class.java).setAction(ACTION_SHOW).putExtra("size", size).putExtra("chat",chat)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
            else ctx.startService(i)
        }

        private val previewState = MutableStateFlow<PreviewSequence<Cue>?>(null)
        val previewProgress = previewState.asStateFlow()

        fun preview(ctx: Context, cue: Cue? = null) {
            if (CallPause.active) return
            previewState.value = PreviewSequence(if (cue == null) Cue.values().toList() else listOf(cue))
            start(ctx)
        }

        fun stopPreview() { previewState.value = null }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, MahiruOverlayService::class.java).setAction(ACTION_HIDE))
        }
    }

    private val chat by lazy { ChatPanel(this,wm) }
    private var chatHidden = false
    private lateinit var wm: WindowManager
    private var view: MahiruView? = null
    private lateinit var params: WindowManager.LayoutParams
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("mahiru_layout", MODE_PRIVATE) }
    private var fraction = 0.32f
    private val dp get() = resources.displayMetrics.density

    private val options by lazy { getSharedPreferences("mahiru_voice", MODE_PRIVATE) }
    private val speech by lazy { MahiruSpeech(this) }
    private val caption by lazy { SpeechBubble(this, wm) }
    private val gate = CompanionSignals.gate
    private var lastDone = gate.completedAt
    private var lastStart = gate.startedAt
    private var wasPaused = false
    private var wasRinging = false
    private var dismissAt = 0L
    private var lastTap = -5000L
    private var sleepAt = SystemClock.elapsedRealtime() + 25_000L
    private var lastSleep = -300_000L
    private var lastError = -30_000L
    private var checkBatteryAt = 0L
    private var warned = false
    private var awayAt = -1L
    private val power by lazy { getSystemService(android.os.PowerManager::class.java) }
    private val lock by lazy { getSystemService(android.app.KeyguardManager::class.java) }
    private val battery by lazy { getSystemService(android.os.BatteryManager::class.java) }
    private val minimize = Runnable { view?.mini = true; layout(); save() }

    private var activePreview: PreviewSequence<Cue>? = null
    private var previewStart = 0L
    private var quietSince: Long? = null
    private var previousMini = false

    private fun finishPreview() {
        stopPreview()
        if (activePreview == null) return
        activePreview = null
        clearLine()
        view?.keepScreenOn = false
        if (previousMini) { view?.mini = true; layout() }
        sleepAt = SystemClock.elapsedRealtime() + 25_000L
    }

    private fun updatePreview(now: Long) {
        var requested = previewState.value
        if (requested == null) { finishPreview(); return }
        if (requested === activePreview) {
            speech.sync()
            if (!options.getBoolean("bubbles", true)) caption.hide()
            view?.mouth = speech.mouth()
            // Count silence only after the player has actually completed preparation/playback.
            quietSince = if (speech.pending()) null else quietSince ?: now
            val quiet = quietSince ?: return
            if (!requested.ready(now - previewStart, now - quiet)) return
            requested = requested.next() ?: run { finishPreview(); return }
            previewState.value = requested
        }
        if (activePreview == null) previousMini = view?.mini == true
        activePreview = requested
        view?.keepScreenOn = true
        previewStart = now
        quietSince = null
        say(requested.cue, true)
    }

    private fun clearLine() {
        caption.hide()
        speech.stop()
        view?.mouth = 0
        view?.reaction = null
        dismissAt = 0L
    }

    private fun say(cue: Cue, preview: Boolean = false) {
        val v = view ?: return
        if (CallPause.active && (cue != Cue.CALL || preview)) return
        if (!preview && (!options.getBoolean(cue.name, true) || viewTesting())) return
        if (preview || cue == Cue.RESTORE) {
            handler.removeCallbacks(minimize)
            v.mini = false
            layout()
        }
        val line = speech.play(cue, preview)
        if (!LiveChat.fullScreen && options.getBoolean("bubbles", true)) caption.show(line, params, bounds()) else caption.hide()
        v.reaction = cue
        v.mouth = 0
        dismissAt = SystemClock.elapsedRealtime() + 6500L
    }

    // Outside events can be synthetic. Never infer a finger just from a busy task.
    private fun physicalFinger(e: MotionEvent): Boolean {
        if (e.pointerCount == 0 || e.deviceId <= 0) return false
        val source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        val device = e.device
        val tool = e.getToolType(0)
        return gate.isPhysical(e.deviceId, e.isFromSource(source), device?.isVirtual,
            tool == MotionEvent.TOOL_TYPE_FINGER, tool == MotionEvent.TOOL_TYPE_UNKNOWN,
            device?.supportsSource(source) == true)
    }

    private fun reactToTouch(e: MotionEvent) {
        if (LiveChat.fullScreen || LiveChat.panelOpen || LiveChat.held) return
        val now = SystemClock.elapsedRealtime()
        if (CallPause.active || lock.isKeyguardLocked || !BridgeState.snapshot.value.running || viewTesting()) return
        if (view?.reaction == Cue.WAIT && speech.playing()) return
        val screenDown = e.isFromSource(android.view.InputDevice.SOURCE_TOUCHSCREEN) ||
            (e.actionMasked == MotionEvent.ACTION_OUTSIDE && e.source == 0)
        when (gate.touch(now, SystemClock.uptimeMillis() - e.eventTime, physicalFinger(e),
            e.downTime.takeIf { it > 0L } ?: e.eventTime, screenDown)) {
            ReactionGate.Hint.WAIT -> say(Cue.WAIT)
            ReactionGate.Hint.REPEAT -> say(Cue.REPEAT)
            null -> Unit
        }
    }

    private fun updateSpeech() {
        val now = SystemClock.elapsedRealtime()
        val paused = CallPause.active
        val ring = CallPause.ringing
        val interactive = power.isInteractive && !lock.isKeyguardLocked
        if (paused || !interactive) finishPreview()
        if (paused != wasPaused || ring != wasRinging) {
            clearLine()
            if (paused) {
                handler.removeCallbacks(minimize)
                if (ring) say(Cue.CALL)
                else if (options.getBoolean(Cue.CALL.name, true)) view?.reaction = Cue.CALL
            } else if (wasPaused && interactive) say(Cue.BACK)
            wasPaused = paused
            wasRinging = ring
        }
        val done = gate.completedAt
        val start = gate.startedAt
        if (!paused && interactive && viewTesting()) {
            lastStart = start
            updatePreview(now)
            return
        }
        if (!interactive) {
            if (awayAt < 0) awayAt = now
            if (!paused && dismissAt > 0) clearLine()
        } else if (awayAt >= 0) {
            if (now - awayAt >= 900_000L && !paused && !gate.busy(now) && dismissAt == 0L) say(Cue.WELCOME)
            awayAt = -1L
            sleepAt = now + 25_000L
        }
        if (!paused && interactive) {
            when {
                gate.completionReady(now, lastDone) && !speech.playing() && view != null -> {
                    lastDone = done
                    say(Cue.DONE)
                }
                start != lastStart && start > done && now - start in 0..2000 && gate.busy(now) -> say(Cue.START)
            }
            if (gate.busy(now) || dismissAt != 0L && view?.reaction != Cue.SLEEP) sleepAt = now + 25_000L
            if (now >= checkBatteryAt && dismissAt == 0L && !viewTesting()) {
                checkBatteryAt = now + 60_000L
                val charge = battery.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
                if (charge >= 20 || battery.isCharging) warned = false
                else if (charge in 0..15 && !warned) { warned = true; say(Cue.BATTERY) }
            }
            if (now >= sleepAt && dismissAt == 0L && !viewTesting() && view?.mini != true) {
                sleepAt = Long.MAX_VALUE
                if (now - lastSleep >= 300_000L) { say(Cue.SLEEP); lastSleep = now }
            }
        }
        lastStart = start
        if (dismissAt > 0L) {
            if (!options.getBoolean("bubbles", true)) caption.hide()
            if (now >= dismissAt && !speech.playing()) {
                clearLine()
                if (paused && options.getBoolean(Cue.CALL.name, true)) view?.reaction = Cue.CALL
            } else {
                speech.sync()
                view?.mouth = speech.mouth()
            }
        }
    }

    private fun viewTesting() = activePreview != null || previewState.value != null

    private val ticker = object : Runnable {
        override fun run() {
            if (LiveChat.fullScreen != chatHidden) {
                chatHidden = LiveChat.fullScreen
                view?.visibility = if (chatHidden) View.INVISIBLE else View.VISIBLE
                if (chatHidden) { chat.close(); caption.hide(true) }
            }
            chat.tick()
            updateSpeech()
            view?.tick()
            handler.postDelayed(this, if (dismissAt > 0L) 55L else MahiruState.TICK_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        LiveChat.init(this)
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createChannel()
        CallPause.start(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_HIDE -> {
                teardown()
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                startForeground(NOTIF_ID, buildNotification())
                show()
                if (intent?.getBooleanExtra("chat",false)==true) chat.open()
                val preset = intent?.getFloatExtra("size", 0f) ?: 0f
                if (preset > 0) {
                    finishPreview()
                    handler.removeCallbacks(minimize)
                    view?.mini = false
                    fraction = preset
                    layout()
                    save()
                }
                handler.removeCallbacks(ticker)
                handler.post(ticker)
            }
        }
        return START_STICKY
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Mahiru overlay", NotificationManager.IMPORTANCE_LOW)
                        .apply { setShowBadge(false) }
                )
            }
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            packageManager.getLaunchIntentForPackage(packageName) ?: Intent(),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .mahiruLook(this, 0xFFB15877.toInt())
            .setContentTitle("Mahiru is on screen")
            .setContentText("Tap to open Connect-win.")
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(open)
            .build()
    }

    private fun show() {
        if (view != null) return
        fraction = prefs.getFloat("width", 0.32f)
        params = WindowManager.LayoutParams(
            1, 1,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            // NOT_FOCUSABLE so touches go through where we don't want them,
            // NOT_TOUCH_MODAL so the rest of the screen still works
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            setFitInsetsTypes(0) // bounds() applies system bars and cutouts once.
            x = prefs.getInt("x", 24)
            y = prefs.getInt("y", 180)
        }
        val v = MahiruView(this)
        v.mini = prefs.getBoolean("mini", false)
        v.stateProvider = { MahiruActivity.state }
        v.onModeChange = { mode ->
            val now = SystemClock.elapsedRealtime()
            sleepAt = now + 25_000L
            if (mode == "error" && now - lastError > 30_000L && !CallPause.active &&
                power.isInteractive && !lock.isKeyguardLocked && now - lastDone > 3000L) {
                say(Cue.ERROR)
                lastError = now
            }
        }
        attachDrag(v)
        view = v
        layout()
        wm.addView(v, params)
        onAppDown = ::reactToTouch
        isRunning = true
    }

    private fun save() {
        prefs.edit().putInt("x", params.x).putInt("y", params.y)
            .putBoolean("mini", view?.mini == true).putFloat("width", fraction).apply()
    }

    private fun bounds() = wm.currentWindowMetrics.let { metrics ->
        val area = metrics.bounds
        val inset = metrics.windowInsets.getInsetsIgnoringVisibility(
            android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
        android.graphics.Rect(inset.left, inset.top, area.width() - inset.right, area.height() - inset.bottom)
    }

    private fun layout(area: android.graphics.Rect = bounds()) {
        val v = view ?: return
        val base = minOf(area.width(), area.height()).coerceAtLeast(1)
        val w = if (v.mini) (48 * dp).toInt() else
            MahiruState.resizedWidth(0, base * fraction + 0.5f, base, (112 * dp).toInt())
        params.width = w
        params.height = if (v.mini) w else (40 * dp + w * 204f / 300).toInt()
        params.x = params.x.coerceIn(area.left, maxOf(area.left, area.right - w))
        params.y = params.y.coerceIn(area.top, maxOf(area.top, area.bottom - params.height))
        if (v.isAttachedToWindow) wm.updateViewLayout(v, params)
        if (dismissAt > 0L) caption.place(params, area)
        v.invalidate()
    }

    override fun onConfigurationChanged(config: android.content.res.Configuration) {
        super.onConfigurationChanged(config)
        layout()
    }

    private fun attachDrag(v: MahiruView) {
        var x = 0f; var y = 0f
        var left = 0; var top = 0; var initial = 0
        var span = 0f
        var pinch = false; var moved = false; var resize = false; var hide = false
        var area = bounds()
        val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        fun distance(e: MotionEvent) = kotlin.math.hypot(e.getRawX(0) - e.getRawX(1), e.getRawY(0) - e.getRawY(1))
        fun base() = minOf(area.width(), area.height()).coerceAtLeast(1)
        fun resizeBy(delta: Float) {
            val w = MahiruState.resizedWidth(initial, delta, base(), (112 * dp).toInt())
            fraction = w.toFloat() / base()
            params.x = if (pinch) left + (initial - w) / 2 else left
            params.y = top
            v.sizePercent = (fraction * 100 + 0.5f).toInt()
            layout(area)
        }
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                // Single outside-down notification only. Never consume the user's touch.
                MotionEvent.ACTION_OUTSIDE -> { reactToTouch(e); return@setOnTouchListener false }
                MotionEvent.ACTION_DOWN -> {
                    area = bounds()
                    x = e.rawX; y = e.rawY; left = params.x; top = params.y
                    initial = params.width
                    pinch = false; moved = false
                    resize = !v.mini && e.y < 40 * dp && e.x < 40 * dp
                    hide = !v.mini && e.y < 40 * dp && e.x > v.width - 40 * dp
                }
                MotionEvent.ACTION_POINTER_DOWN -> if (!v.mini && e.pointerCount == 2) {
                    pinch = true; span = distance(e); initial = params.width
                    left = params.x; top = params.y
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - x; val dy = e.rawY - y
                    if (pinch && e.pointerCount == 2) {
                        resizeBy(distance(e) - span)
                    } else if (!pinch && (moved || kotlin.math.hypot(dx, dy) > slop)) {
                        moved = true
                        if (resize) resizeBy(dx) else {
                            params.x = left + dx.toInt(); params.y = top + dy.toInt()
                            layout(area)
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.sizePercent = null
                    if (!pinch && !moved && e.actionMasked == MotionEvent.ACTION_UP) {
                        when {
                            v.mini -> { v.mini = false; layout(area); say(Cue.RESTORE) }
                            hide -> {
                                handler.removeCallbacks(minimize)
                                if (viewTesting()) { finishPreview(); v.mini = true }
                                else if (CallPause.active || !options.getBoolean(Cue.MINI.name, true)) v.mini = true
                                else { say(Cue.MINI); handler.postDelayed(minimize, 1200L) }
                            }
                            e.y < 40*dp && !resize -> if (!CallPause.active) chat.open()
                            resize -> fraction = MahiruState.nextSize(initial.toFloat() / base())
                            else -> {
                                val now = SystemClock.elapsedRealtime()
                                if (physicalFinger(e) && now - lastTap >= 4000L && e.y >= 40*dp) {
                                    lastTap = now
                                    sleepAt = now + 25_000L
                                    say(Cue.TAP)
                                }
                            }
                        }
                    }
                    layout(area)
                    save()
                }
            }
            true
        }
    }

    private fun teardown() {
        chat.close()
        finishPreview()
        handler.removeCallbacks(minimize)
        clearLine()
        caption.hide(true)
        handler.removeCallbacks(ticker)
        view?.let {
            try { wm.removeViewImmediate(it) } catch (_: Exception) {}
        }
        view = null
        onAppDown = null
        isRunning = false
        // stopForeground(Boolean) was removed in API 30; the Int form is the
        // one to use and minSdk here is 30.
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        teardown()
        CallPause.stop(this)
        super.onDestroy()
    }
}
