package com.cid0980.connectwin.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import androidx.core.content.ContextCompat
import com.cid0980.connectwin.R

/**
 * Draws Mahiru on a Canvas — a direct port of overlay_char.py `AgentBuddy`.
 *
 * Layout (identical to the desktop original):
 *   y 0..44    live speech bubble (status dot, label, wrapped text)
 *   y 44..50   bubble tail + gap
 *   y 50..254  the baked 300x204 scene (girl, desk, monitor)
 *
 * Kept deliberately close to the Python so the two look the same: same
 * palette, same rects, same frame selection, same procedural extras.
 */
class MahiruView(context: Context) : android.view.View(context) {

    // ---- palette, lifted verbatim from overlay_char.py -------------------
    private val BUBBLE = Color.parseColor("#ffffff")
    private val BUBBLE_LINE = Color.parseColor("#d5daf0")
    private val INK = Color.parseColor("#20243a")
    private val SCREEN_IDLE = Color.parseColor("#121a33")
    private val ERROR_EDGE = Color.parseColor("#f3b4bd")

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val frames = HashMap<String, Drawable?>()

    private var mode: String = "idle"
    private var event: MahiruState.Event? = null
    private var lastEventTs: Long = System.currentTimeMillis()
    /** Optional live screenshot of the phone, shown inside her monitor. */
    private var shot: Drawable? = null
    private var shotTs: Long = 0L

    /** Externally supplied state reader; the service wires this to the bridge. */
    var stateProvider: (() -> MahiruState.State)? = null

    /** Notified whenever the mode changes so the service can log/animate. */
    var onModeChange: ((String) -> Unit)? = null

    private val steamPath = Path()

    init {
        // load the seven baked frames
        listOf("idle", "idle_blink", "sleepy", "busy", "busy_a", "busy_b", "error").forEach { name ->
            val id = resources.getIdentifier("mahiru_$name", "drawable", context.packageName)
            frames[name] = if (id != 0) ContextCompat.getDrawable(context, id) else null
        }
    }

    var mini = false
    private val avatar = ContextCompat.getDrawable(context, R.drawable.mahiru_avatar)
    private val dp = resources.displayMetrics.density
    private var demoStart: Long? = null
    private var pose: String? = null
    fun testPoses() {
        demoStart = android.os.SystemClock.uptimeMillis()
        invalidate()
    }

    fun setScreenshot(d: Drawable?, ts: Long) {
        if (ts != shotTs) {
            shot = d
            shotTs = ts
            invalidate()
        }
    }

    // ------------------------------------------------------------------ tick
    /** Called by the service every MahiruState.TICK_MS. */
    fun tick() {
        val now = System.currentTimeMillis()
        val st = try {
            stateProvider?.invoke() ?: MahiruState.State()
        } catch (_: Exception) {
            MahiruState.State()
        }

        val newMode = MahiruState.modeFor(st, now)
        val ev = st.events.lastOrNull()
        if (ev != null) lastEventTs = ev.ts
        if (newMode != mode) {
            mode = newMode
            onModeChange?.invoke(newMode)
        }
        event = ev

        invalidate()
    }

    // ---------------------------------------------------------------- drawing
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = System.currentTimeMillis()

        if (mini) {
            avatar?.setBounds(0, 0, width, height)
            avatar?.draw(canvas)
            return
        }
        pose = demoStart?.let { MahiruState.preview(android.os.SystemClock.uptimeMillis() - it) }
        if (pose == null) demoStart = null
        val scale = width / MahiruState.CANVAS_W
        canvas.save()
        canvas.translate(0f, height - scale * MahiruState.CANVAS_H)
        canvas.scale(scale, scale)
        drawScene(canvas, now)
        if (pose == null) drawExtras(canvas, now)
        canvas.restore()
        drawBubble(canvas)
    }

    private fun drawScene(canvas: Canvas, now: Long) {
        val want = pose ?: MahiruState.frameFor(mode, now, lastEventTs)
        val d = frames[want] ?: frames["idle"]

        val shiver = MahiruState.shiverOffset(pose ?: mode, now)
        val top = MahiruState.BAND_H
        if (d != null) {
            d.setBounds(
                shiver.toInt(),
                top.toInt(),
                (shiver + MahiruState.CANVAS_W).toInt(),
                (top + MahiruState.CANVAS_H - MahiruState.BAND_H).toInt()
            )
            d.draw(canvas)
        } else {
            // graceful fallback: a dim panel if the art is missing
            paint.color = SCREEN_IDLE
            canvas.drawRect(0f, top, MahiruState.CANVAS_W, MahiruState.CANVAS_H, paint)
        }
    }

    /** The procedural extras: Zzz / keys + notes / steam / flash. Ported verbatim. */
    private fun drawExtras(canvas: Canvas, now: Long) {
        val B = MahiruState.BAND_H
        val t = ((now / MahiruState.TICK_MS) % 100000L).toInt()   // the Python's self.t

        // Zzz — only once she has actually dozed off (frame == sleepy), never
        // during the 25 s of plain idle before that. Mirrors #ZZZ1.
        val frame = MahiruState.frameFor(mode, now, lastEventTs)
        if (frame == "sleepy") {
            val zs = listOf(Triple(262f, 104f, 8f), Triple(271f, 93f, 10f), Triple(282f, 80f, 12f))
            textPaint.typeface = Typeface.create("sans-serif", Typeface.BOLD)
            textPaint.color = Color.parseColor("#8a93b8")
            zs.forEachIndexed { i, (zx, zy, sz) ->
                if ((t / 6 + i) % 3 != 0) {
                    textPaint.textSize = sz
                    canvas.drawText("z", zx, zy + B - (t % 6), textPaint)
                }
            }
            textPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }

        // typing: little blue key lights + drifting ♪ · notes
        if (mode == "command" || mode == "type" || mode == "keys") {
            paint.color = Color.parseColor("#5b8fd6")
            for (i in 0 until 3) {
                val kx = (160 + ((t * 37 + i * 53) % 120)).toFloat()
                val ky = (190 + B + ((t * 11 + i * 7) % 9)).toFloat()
                canvas.drawCircle(kx, ky, 2f, paint)
            }
            if (t % 4 == 0) {
                textPaint.color = Color.parseColor("#a5b4fc")
                textPaint.textSize = 8f
                for (i in 0 until 2) {
                    val x = (150 + ((t * 13 + i * 29) % 60)).toFloat()
                    canvas.drawText(if (i == 1) "♪" else "·", x, (172 + B - (t % 4) * 2).toFloat(), textPaint)
                }
            }
        }

        // steam curls rising from her cup, always on idle
        if (mode == "idle") {
            paint.color = Color.parseColor("#cfd5ea")
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2f
            paint.strokeCap = Paint.Cap.ROUND
            for (i in 0 until 2) {
                val y0 = (164 + B - ((t * 2 + i * 9) % 18)).toFloat()
                val x0 = (271 + i * 6).toFloat() + (kotlin.math.sin((t + i * 3) / 3.0) * 2).toFloat()
                steamPath.reset()
                steamPath.moveTo(x0, y0)
                steamPath.quadTo(x0 + 2, y0 - 4, x0, y0 - 8)
                canvas.drawPath(steamPath, paint)
            }
            paint.style = Paint.Style.FILL
            paint.strokeCap = Paint.Cap.BUTT
        }

        // white stippled flash behind the monitor on failure — 10 Hz blink
        if (mode == "error" && (now / 100L) % 2 == 1L) {
            paint.color = Color.argb(128, 255, 255, 255)
            canvas.drawRect(15f, 93f + B, 143f, 161f + B, paint)
        }
        // same flash for 350 ms after a fresh screenshot
        if (mode == "screenshot" && (now - lastEventTs) < 350L) {
            paint.color = Color.argb(128, 255, 255, 255)
            canvas.drawRect(15f, 93f + B, 143f, 161f + B, paint)
        }
    }

    private fun drawBubble(canvas: Canvas) {
        val mid = 18f * dp
        paint.color = BUBBLE
        canvas.drawRoundRect(0f, 0f, width.toFloat(), mid * 2, mid, mid, paint)
        paint.color = if (pose != null) 0xff8757c6.toInt() else MahiruState.statusColor(mode)
        canvas.drawCircle(11 * dp, mid, 3 * dp, paint)
        textPaint.color = INK
        textPaint.textSize = 11 * dp
        textPaint.typeface = Typeface.DEFAULT_BOLD
        val label = pose?.replace('_', ' ') ?: when (mode) {
            "error" -> "Error ${event?.status ?: ""}"
            "idle" -> if (MahiruState.frameFor(mode, System.currentTimeMillis(), lastEventTs) == "sleepy") "Sleepy" else "Idle"
            "command" -> "Command"
            "type" -> "Typing"
            "other" -> "Working"
            else -> mode
        }
        canvas.save()
        canvas.clipRect(0f, 0f, width - 34 * dp, mid * 2)
        canvas.drawText(label.replaceFirstChar { it.uppercase() }, 18 * dp, mid + 4 * dp, textPaint)
        canvas.restore()
        paint.color = 0xffede9fe.toInt()
        canvas.drawCircle(width - mid, mid, 14 * dp, paint)
        paint.color = INK
        canvas.drawRoundRect(width - 24 * dp, mid - dp, width - 12 * dp, mid + dp, dp, dp, paint)
    }
}
