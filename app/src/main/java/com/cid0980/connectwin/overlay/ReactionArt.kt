package com.cid0980.connectwin.overlay

import android.content.res.Resources
import android.graphics.*
import com.cid0980.connectwin.R
import com.cid0980.connectwin.overlay.MahiruSpeech.Cue
import kotlin.math.*

/** Mesh anchors and facial landmarks are in the artist's 1264 x 848 coordinates. */
internal class ReactionArt(private val res: Resources) {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val curve = Path()
    private val vertices = FloatArray(33 * 25 * 2)
    private val cache = android.util.LruCache<Int, Bitmap>(3)

    private val area = RectF(0f, 0f, 1264f, 848f)
    private fun bitmap(id: Int) = cache.get(id) ?: BitmapFactory.decodeResource(res, id).also { cache.put(id, it) }

    fun draw(c: Canvas, cue: Cue, age: Long, mouth: Int) {
        val sprite = bitmap(cue.art)
        c.save()
        c.translate(0f, MahiruState.BAND_H)
        c.scale(300f / 1264, 204f / 848)
        val lift = (1f - age / 510f).coerceIn(0f, 1f).pow(2)
        val sway = sin(age / 145f) * exp(-age / 2400f)
        val dx = when (cue) {
            Cue.WELCOME, Cue.MINI, Cue.RESTORE -> 30f * sway
            Cue.REPEAT -> 13f * sway
            else -> 0f
        }
        val dy = when (cue) {
            Cue.CALL, Cue.BACK -> 0f
            Cue.SLEEP -> 9f * sway
            Cue.START, Cue.REPEAT -> 12f * sway
            else -> 48f * lift + 5f * sway
        }
        val blink = age % 3400 in 2030..2160 && cue !in closed
        var index = 0
        for (j in 0..24) for (i in 0..32) {
            val x = i * 39.5f
            val y = j * (848f / 24)
            val weight = ((1f - abs(x - cue.handX) / 169f).coerceAtLeast(0f) *
                (1f - abs(y - cue.handY) / 225f).coerceAtLeast(0f) *
                ((x - 630f) / 56).coerceIn(0f, 1f) * ((848 - y) / 80).coerceIn(0f, 1f) *
                (y / 70).coerceIn(0f, 1f))
            val eyeY = if (x < 910) 318f else 283f
            val lid = if (blink && x in 800f..1030f && abs(y - eyeY) < 43) (eyeY - y) * .87f else 0f
            vertices[index++] = x + dx * weight
            vertices[index++] = y + dy * weight + lid
        }
        c.drawBitmapMesh(sprite, 32, 24, vertices, 0, null, 0, ink)
        // Pivot rigid phone and fingers around the cuff, keeping the desk still.
        if (cue == Cue.CALL || cue == Cue.BACK) {
            c.save()
            val incoming = cue == Cue.CALL
            if (incoming) c.rotate(-39f * lift + sway, 734f, 603f)
            else c.rotate(27f * lift, 610f, 723f)
            c.drawBitmap(bitmap(if (incoming) R.drawable.hand_06 else R.drawable.hand_07), null, area, ink)
            c.restore()
        }
        c.translate(cue.x.toFloat(), cue.y.toFloat())
        c.rotate(-12f)
        ink.color = 0xff8c4e49.toInt()
        if (mouth == 0) {
            ink.style = Paint.Style.STROKE
            ink.strokeWidth = 3.6f
            curve.rewind(); curve.moveTo(-17f, 0f)
            curve.quadTo(0f, if (cue in worried) -11f else 11f, 17f, 0f)
            c.drawPath(curve, ink)
            ink.style = Paint.Style.FILL
        } else {
            val w = if (cue == Cue.CALL || cue == Cue.TAP) 11f else 10f + mouth * 4f
            val h = 3f + mouth * 5f
            c.drawOval(-w, -h, w, h, ink)
            ink.color = 0xffef9796.toInt()
            c.drawOval(-.77f*w, -.1f*h, .77f*w, .9f*h, ink)
        }
        c.restore()
    }
    private val worried = setOf(Cue.ERROR, Cue.REPEAT, Cue.BATTERY)
    private val closed = setOf(Cue.SLEEP, Cue.MINI, Cue.ERROR, Cue.DONE, Cue.RESTORE)
}
