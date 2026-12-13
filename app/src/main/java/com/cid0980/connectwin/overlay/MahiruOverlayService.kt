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

        /** Set by the bridge so the service knows where to poll. */
        @Volatile var bridgeUrl: String = ""
        @Volatile var bridgeToken: String = ""

        fun start(ctx: Context) {
            val i = Intent(ctx, MahiruOverlayService::class.java).setAction(ACTION_SHOW)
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
    private var poller: MahiruStatePoller? = null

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
            else -> show()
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

        val density = resources.displayMetrics.density
        val w = (MahiruState.CANVAS_W * density).toInt()
        val h = (MahiruState.CANVAS_H * density).toInt()

        params = WindowManager.LayoutParams(
            w, h,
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
            x = 24
            y = 180
        }

        val v = MahiruView(this)
        v.stateProvider = { poller?.snapshot() ?: MahiruState.State() }
        v.onModeChange = { /* could vibrate / log here */ }
        attachDrag(v)
        wm.addView(v, params)
        view = v
        isRunning = true

        poller = MahiruStatePoller(bridgeUrl, bridgeToken).also { it.start() }
        handler.post(ticker)
    }

    /** Drag to move; double-tap opens the bridge dashboard. */
    private fun attachDrag(v: MahiruView) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var lastTap = 0L

        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    startX = params.x; startY = params.y
                    val now = System.currentTimeMillis()
                    if (now - lastTap < 300) {
                        // double tap -> open bridge UI
                        if (bridgeUrl.isNotBlank()) {
                            startActivity(
                                Intent(Intent.ACTION_VIEW, android.net.Uri.parse(bridgeUrl))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    }
                    lastTap = now
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val (nx, ny) = MahiruState.clampDrag(
                        startX + (e.rawX - downX),
                        startY + (e.rawY - downY),
                        v.width.toFloat(), v.height.toFloat(),
                        resources.displayMetrics.widthPixels,
                        resources.displayMetrics.heightPixels
                    )
                    params.x = nx.toInt()
                    params.y = ny.toInt()
                    view?.let { wm.updateViewLayout(it, params) }
                    true
                }
                else -> false
            }
        }
    }

    private fun teardown() {
        handler.removeCallbacks(ticker)
        poller?.stop()
        poller = null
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
