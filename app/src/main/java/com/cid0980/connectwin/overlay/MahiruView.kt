package com.cid0980.connectwin.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import com.cid0980.connectwin.overlay.MahiruSpeech.Cue
import androidx.core.content.ContextCompat
import com.cid0980.connectwin.R

/** Fixed 40dp controls above a uniformly scaled 300x204 transparent scene. */
class MahiruView(context: Context) : android.view.View(context) {

    // ---- palette, lifted verbatim from overlay_char.py -------------------
    private val BUBBLE = Color.parseColor("#ffffff")
    private val INK = Color.parseColor("#20243a")

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private var mode: String = "idle"
    private var lastEventTs: Long = System.currentTimeMillis()
    /** Externally supplied state reader; the service wires this to the bridge. */
    var stateProvider: (() -> MahiruState.State)? = null

    /** Notified whenever the mode changes so the service can log/animate. */
    var onModeChange: ((String) -> Unit)? = null

    var mini = false
    private val avatar = ContextCompat.getDrawable(context, R.drawable.mahiru_avatar)
    private val dp = resources.displayMetrics.density
    var sizePercent: Int? = null
    private val art = ReactionArt(resources)
    var mouth = 0
    var reaction: MahiruSpeech.Cue? = null
        set(value) { field = value; invalidate() }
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
        val scale = width / MahiruState.CANVAS_W
        canvas.save()
        canvas.translate(0f, height - scale * MahiruState.CANVAS_H)
        canvas.scale(scale, scale)
        val active = MahiruState.frameFor(mode, now, lastEventTs)
        val cue = reaction ?: when (active) {
            "error" -> Cue.ERROR
            "sleepy" -> Cue.SLEEP
            else -> null
        }
        val typing = active == "busy_a" || active == "busy_b" ||
            mode in typingModes
        if (art.draw(canvas, cue, mouth, typing, false)) {
            postInvalidateDelayed(30)
        }
        if (reaction == null && (active.startsWith("busy") || active == "error" || active == "sleepy")) {
            val message = when (active) {
                "busy_a" -> "> _"
                "busy_b" -> ">> _"
                "error" -> "!"
                "sleepy" -> "Zzz"
                else -> "..."
            }
            textPaint.textSize = 22f
            textPaint.typeface = Typeface.MONOSPACE
            textPaint.color = if (active == "error") 0xffff96a4.toInt() else 0xff9adeff.toInt()
            canvas.drawText(message, 79f - textPaint.measureText(message) / 2, 186f, textPaint)
        }
        canvas.restore()
        drawBubble(canvas)
    }

    private val typingModes = setOf("command", "type", "keys")

    private fun drawBubble(canvas: Canvas) {
        val mid = 20f * dp
        paint.color = BUBBLE
        canvas.drawRoundRect(0f, 0f, width.toFloat(), mid * 2, mid, mid, paint)
        paint.color = 0xffede9fe.toInt()
        canvas.drawCircle(mid, mid, 16 * dp, paint)
        canvas.drawCircle(width - mid, mid, 16 * dp, paint)
        paint.color = 0xff503797.toInt()
        paint.strokeWidth = 2 * dp
        paint.strokeCap = Paint.Cap.ROUND
        canvas.drawLine(width - mid - 6*dp, mid, width - mid + 6*dp, mid, paint)
        canvas.drawLine(mid - 8*dp, mid, mid + 8*dp, mid, paint)
        for (side in listOf(-1, 1)) for (dir in listOf(-1, 1)) {
            canvas.drawLine(mid + side*8*dp, mid, mid + side*4*dp, mid + dir*4*dp, paint)
        }
        paint.strokeCap = Paint.Cap.BUTT
        val name = when (mode) {
            "idle" -> if (MahiruState.frameFor(mode, System.currentTimeMillis(), lastEventTs) == "sleepy") "Sleepy" else "Idle"
            "type", "keys" -> "Typing"
            "screenshot" -> "Screen"
            "command" -> "Running"
            "other" -> "Working"
            else -> mode
        }
        val spoken = reaction?.title
        val label = sizePercent?.let { "$it%" } ?: spoken ?: name.replaceFirstChar { it.uppercase() }
        textPaint.color = if (mode == "error" && reaction == null) 0xffb42332.toInt() else INK
        textPaint.typeface = Typeface.DEFAULT_BOLD
        textPaint.textSize = 12 * dp
        val space = (width - 76 * dp).coerceAtLeast(1f)
        textPaint.textSize *= minOf(1f, space / textPaint.measureText(label).coerceAtLeast(1f))
        canvas.drawText(label, (width - textPaint.measureText(label)) / 2,
            mid - (textPaint.ascent() + textPaint.descent()) / 2, textPaint)
    }
}
