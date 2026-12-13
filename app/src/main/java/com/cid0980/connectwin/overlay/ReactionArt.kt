package com.cid0980.connectwin.overlay

import android.content.res.Resources
import android.graphics.*
import android.os.SystemClock
import com.cid0980.connectwin.R
import com.cid0980.connectwin.overlay.MahiruSpeech.Cue
import kotlin.math.*

/** Single stage for speech, idle and typing. The mouth is drawn once, after the arms. */
internal class ReactionArt(private val res: Resources) {
    private val desk = DeskScreen(res)
    private var deskMode = "idle"
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val curve = Path()
    private val vertices = FloatArray(33 * 25 * 2)
    private val cache = android.util.LruCache<Int, Bitmap>(5)
    private val area = RectF(0f, 0f, 1264f, 848f)
    private val mix = Paint().apply { blendMode = BlendMode.PLUS }
    private val closed = setOf(Cue.SLEEP, Cue.MINI, Cue.ERROR, Cue.DONE, Cue.RESTORE)
    private val worried = setOf(Cue.ERROR, Cue.REPEAT, Cue.BATTERY)
    private fun bitmap(id: Int) = cache.get(id) ?: BitmapFactory.decodeResource(res, id).also { cache.put(id, it) }
    private var current: Cue? = null
    private var previous: Cue? = null
    private var changeAt = 0L
    private var previousStart = 0L
    private var last = 0L
    private var jaw = 0f
    private var spread = .5f
    private var smile = 1f
    private var typing = 0f
    private var breath = 0f
    private var eyelids = 0f

    fun draw(c: Canvas, target: Cue?, mouth: Int, keys: Boolean, forceBlink: Boolean, mode: String): Boolean {
        deskMode = mode
        val now = SystemClock.elapsedRealtime()
        val dt = if (last == 0L) 0L else now - last
        last = now
        if (current != target) {
            previous = current
            previousStart = changeAt
            current = target
            changeAt = now
        }
        val age = now - changeAt
        val duration = when (target) {
            Cue.CALL -> 1550f
            Cue.BACK -> 1230f
            Cue.SLEEP -> 1250f
            null -> 760f
            else -> 880f
        }
        val progress = (age / duration).coerceIn(0f, 1f)
        val blend = Motion.ease((progress - .04f) / .45f)
        val desired = mouth / 10 / 9f
        jaw = Motion.approach(jaw, desired, dt, if (desired > jaw) 43f else 58f)
        spread = Motion.approach(spread, if (mouth == 0) .5f else mouth % 10 / 4f, dt, 74f)
        smile = Motion.approach(smile, if (target in worried) -1f else 1f, dt, 145f)
        typing = Motion.approach(typing, if (keys && target == null) 1f else 0f, dt, 135f)
        breath = 3.8f * sin((now % 4600L) * (2f * PI.toFloat() / 4600f))
        eyelids = if (forceBlink) 1f else Motion.blink(now)
        c.save()
        c.translate(0f, MahiruState.BAND_H)
        c.scale(300f / 1264, 204f / 848)
        if (blend < 1f && previous != current) {
            // Premultiplied layers: at no point does the wallpaper shine through the face.
            c.saveLayer(area, null)
            c.saveLayerAlpha(area, ((1 - blend) * 255).roundToInt())
            pose(c, previous, now - previousStart, 1f - blend, now)
            c.restore()
            mix.alpha = (blend * 255).roundToInt()
            c.saveLayer(area, mix)
            pose(c, current, age, Motion.ease(progress), now)
            c.restore()
            c.restore()
        } else pose(c, current, age, Motion.ease(progress), now)
        lips(c)
        c.restore()
        return progress < 1f || jaw > 0f || typing > .01f || eyelids > 0f || (target != null && age < 6500)
    }

    private fun pose(c: Canvas, cue: Cue?, age: Long, raised: Float, now: Long) {
        val sprite = bitmap(cue?.art ?: R.drawable.cue_rest)
        val lift = 1f - raised
        val sway = sin(age / 205f) * exp(-age / 2450f) * raised
        val dx = when (cue) {
            Cue.WELCOME, Cue.MINI, Cue.RESTORE -> 28f * sway
            Cue.REPEAT -> 10f * sway
            else -> 0f
        }
        val dy = when (cue) {
            Cue.CALL, Cue.BACK, null -> 0f
            Cue.SLEEP -> 8f * sway + 30f * lift
            Cue.START, Cue.REPEAT -> 9f * sway + 23f * lift
            else -> 68f * lift + 5f * sway
        }
        val tap = typing * sin((now % 360L) * PI.toFloat() / 180f) * 8f
        var index = 0
        for (j in 0..24) for (i in 0..32) {
            val x = i * 39.5f
            val y = j * (848f / 24)
            val head = Motion.ease((x - 650f) / 155f) * Motion.ease((630f - y) / 208f) * Motion.ease(y / 95f)
            val distance = (abs(x - 919f) / 125f).coerceIn(0f, 1f)
            val weight = if (cue == null) 0f else
                Motion.ease(1f - abs(x - cue.handX) / 175f) * Motion.ease(1f - abs(y - cue.handY) / 230f) *
                Motion.ease((x - 630f) / 56f) * Motion.ease((848f - y) / 92f) * Motion.ease(y / 70f) *
                (1f - head * (1f - distance))
            val eyeY = if (x < 910) 318f else 283f
            val lid = if (cue !in closed && x in 800f..1030f && abs(y - eyeY) < 43)
                (eyeY - y) * .93f * eyelids else 0f
            val fingers = if (cue == null) tap * Motion.ease(1f - abs(y - 765f) / 65f) *
                (Motion.ease(1f - abs(x - 815f) / 88f) - Motion.ease(1f - abs(x - 910f) / 80f)) else 0f
            vertices[index++] = x + dx * weight
            vertices[index++] = y + dy * weight + lid + breath * head + fingers
        }
        c.drawBitmapMesh(sprite, 32, 24, vertices, 0, null, 0, ink)
        desk.draw(c, current, deskMode, now)
        if (cue == Cue.CALL || cue == Cue.BACK) {
            c.save()
            val incoming = cue == Cue.CALL
            if (incoming) c.rotate(-46f * lift + sway, 734f, 603f)
            else c.rotate(27f * lift, 610f, 723f)
            c.drawBitmap(bitmap(if (incoming) R.drawable.hand_06 else R.drawable.hand_07), null, area, ink)
            c.restore()
        }
    }

    private fun lips(c: Canvas) {
        c.save()
        c.translate(919f, 377f + breath)
        c.rotate(-12f)
        val w = 17f + (spread - .5f) * 18f + jaw * 3f
        val h = jaw * (20f - 7f * spread)
        val bend = smile * (1 - jaw) * 9f
        ink.color = 0xff8c4e49.toInt()
        curve.rewind()
        curve.moveTo(-w, 0f)
        curve.quadTo(0f, bend - h * 1.45f, w, 0f)
        curve.quadTo(0f, bend + h * 2.1f, -w, 0f)
        ink.style = Paint.Style.FILL_AND_STROKE
        ink.strokeWidth = 3f
        ink.strokeCap = Paint.Cap.ROUND
        c.drawPath(curve, ink)
        ink.style = Paint.Style.FILL
        if (jaw > .16f) {
            ink.color = 0xffef9796.toInt()
            c.drawOval(-.66f*w, bend*.5f, .66f*w, bend*.5f + .84f*h, ink)
        }
        ink.color = Color.WHITE
        c.restore()
    }
}
