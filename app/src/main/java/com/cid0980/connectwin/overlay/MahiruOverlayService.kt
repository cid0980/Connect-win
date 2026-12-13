package com.cid0980.connectwin.overlay

import android.app.Notification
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
        private const val CHANNEL_ID = "mahiru_overlay"
        private const val NOTIF_ID = 4011

        const val ACTION_SHOW = "com.cid0980.connectwin.SHOW_MAHIRU"
        const val ACTION_HIDE = "com.cid0980.connectwin.HIDE_MAHIRU"

        /** True while the overlay view is attached; drives the toggle button. */
        @Volatile var isRunning: Boolean = false

        fun start(ctx: Context, demo: Boolean = false) {
            val i = Intent(ctx, MahiruOverlayService::class.java).setAction(ACTION_SHOW).putExtra("demo", demo)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
            else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, MahiruOverlayService::class.java).setAction(ACTION_HIDE))
        }
    }

    private lateinit var wm: WindowManager
    private var view: MahiruView? = null
    private lateinit var params: WindowManager.LayoutParams
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("mahiru_layout", MODE_PRIVATE) }
    private var fraction = 0.32f
    private val dp get() = resources.displayMetrics.density

    private val ticker = object : Runnable {
        override fun run() {
            view?.tick()
            handler.postDelayed(this, MahiruState.TICK_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_HIDE -> {
                teardown()
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                show()
                if (intent?.getBooleanExtra("demo", false) == true) {
                    view?.mini = false
                    layout()
                    save()
                    view?.testPoses()
                }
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
            .setContentTitle("Mahiru is on screen")
            .setContentText("Watching the bridge for activity")
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setOngoing(true)
            .setContentIntent(open)
            .build()
    }

    private fun show() {
        if (view != null) return
        startForeground(NOTIF_ID, buildNotification())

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
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt("x", 24)
            y = prefs.getInt("y", 180)
        }
        val v = MahiruView(this)
        v.mini = prefs.getBoolean("mini", false)
        v.stateProvider = { MahiruActivity.state }
        attachDrag(v)
        view = v
        layout()
        wm.addView(v, params)
        isRunning = true
        handler.post(ticker)
    }

    private fun save() {
        prefs.edit().putInt("x", params.x).putInt("y", params.y)
            .putBoolean("mini", view?.mini == true).putFloat("width", fraction).apply()
    }

    private fun layout() {
        val v = view ?: return
        val m = resources.displayMetrics
        val base = minOf(m.widthPixels, m.heightPixels)
        val w = if (v.mini) 48 * dp else maxOf(110 * dp, base * fraction)
        params.width = w.toInt()
        params.height = if (v.mini) params.width else (36 * dp + w * 204 / 300).toInt()
        params.x = params.x.coerceIn(0, maxOf(0, m.widthPixels - params.width))
        params.y = params.y.coerceIn(0, maxOf(0, m.heightPixels - params.height - (48 * dp).toInt()))
        if (v.isAttachedToWindow) wm.updateViewLayout(v, params)
        v.invalidate()
    }

    override fun onConfigurationChanged(config: android.content.res.Configuration) {
        super.onConfigurationChanged(config)
        layout()
    }

    private fun attachDrag(v: MahiruView) {
        var x = 0f; var y = 0f
        var left = 0; var top = 0
        var span = 0f; var initial = 0f
        var pinch = false; var moved = false
        val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        fun distance(e: MotionEvent) = kotlin.math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    x = e.rawX; y = e.rawY; left = params.x; top = params.y
                    pinch = false; moved = false
                }
                MotionEvent.ACTION_POINTER_DOWN -> if (!v.mini && e.pointerCount == 2) {
                    pinch = true; span = distance(e).coerceAtLeast(1f); initial = fraction
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - x; val dy = e.rawY - y
                    if (pinch && e.pointerCount == 2) {
                        fraction = (initial * distance(e) / span).coerceIn(0.25f, 0.85f)
                        layout()
                    } else if (!pinch && (moved || kotlin.math.hypot(dx, dy) > slop)) {
                        moved = true
                        params.x = left + dx.toInt(); params.y = top + dy.toInt()
                        layout()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (!pinch && !moved && (v.mini || (e.y < 36 * dp && e.x > v.width - 36 * dp))) {
                        v.mini = !v.mini
                        layout()
                    }
                    save()
                }
            }
            true
        }
    }

    private fun teardown() {
        handler.removeCallbacks(ticker)
        view?.let {
            try { wm.removeViewImmediate(it) } catch (_: Exception) {}
        }
        view = null
        isRunning = false
        // stopForeground(Boolean) was removed in API 30; the Int form is the
        // one to use and minSdk here is 30.
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }
}
