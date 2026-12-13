package com.cid0980.connectwin.overlay

import android.content.res.Resources
import android.graphics.*
import com.cid0980.connectwin.LiveChat
import com.cid0980.connectwin.R
import com.cid0980.connectwin.overlay.MahiruSpeech.Cue
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.sin

/** Synthetic desktop only: no text from the device, clipboard, audit log or requests. */
internal class DeskScreen(private val res: Resources) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
        strokeCap = Paint.Cap.ROUND
    }
    private val clockFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
    private val dateFormat = DateTimeFormatter.ofPattern("EEE  •  dd MMM", Locale.US)
    private var minute = -1L
    private var clock = ""
    private var date = ""
    private var skyId = 0
    private lateinit var sky: Bitmap
    private var current = "idle"
    private var old = "idle"
    private var since = 0L
    private val rect = RectF(0f,0f,276f,146f)
    private val pointer = Path().apply {
        moveTo(0f,0f); lineTo(4f,32f); lineTo(11f,24f); lineTo(18f,36f)
        lineTo(25f,32f); lineTo(18f,20f); lineTo(30f,19f); close()
    }
    private val white = Color.WHITE
    private val mint = 0xff82f4cd.toInt()
    private val pink = 0xffffa6c4.toInt()
    private val blue = 0xff86d8ff.toInt()
    private val yellow = 0xffffdc92.toInt()
    private val ink = 0xff1a2141.toInt()
    private val palette = intArrayOf(pink,blue,mint,yellow)
    private fun refresh() {
        val key = System.currentTimeMillis() / 60000L
        if (key == minute) return
        minute = key
        val t = LocalDateTime.now()
        clock = t.format(clockFormat)
        date = t.format(dateFormat).uppercase(Locale.US)
        val id = when (t.hour) {
            in 6..15 -> R.drawable.sky_morning
            in 16..19 -> R.drawable.sky_dusk
            else -> R.drawable.sky_night
        }
        if (id != skyId) { skyId = id; sky = BitmapFactory.decodeResource(res,id) }
    }
    private fun select(cue: Cue?, mode: String) = when (cue) {
        Cue.DONE -> "Done"
        Cue.CALL -> "Incoming call"
        Cue.BACK -> "Call ended"
        Cue.ERROR -> "Error"
        Cue.BATTERY -> "Low battery"
        Cue.SLEEP -> "sleep"
        Cue.TAP -> "Hi, Cid!"
        Cue.WELCOME, Cue.RESTORE -> "Welcome"
        Cue.MINI -> "Bye, Cid!"
        Cue.REPEAT, Cue.WAIT -> "Busy"
        else -> when (mode) {
            "command", "type", "keys", "clipboard" -> "code"
            "screenshot" -> "capture"
            "files" -> "files"
            "idle" -> if (cue == Cue.START) "Starting" else "idle"
            "error" -> "Error"
            else -> "desktop"
        }
    }
    fun draw(c: Canvas, cue: Cue?, mode: String, now: Long) {
        refresh()
        val next = when {
            cue==Cue.CALL -> select(cue,mode)
            LiveChat.held -> if (LiveChat.state()=="stopped") "Stopped" else "Paused"
            LiveChat.replies>0 && now-LiveChat.lastReplyAt < 6000L -> "New reply"
            now-LiveChat.lastAckAt < 2500L -> "Read"
            else -> select(cue,mode)
        }
        if (next != current) { old = current; current = next; since = now }
        val f = Motion.ease((now - since) / 430f)
        c.save()
        c.translate(58f,384f); c.scale(2f,2f); c.clipRect(rect)
        paint.color = white
        c.drawBitmap(sky, null, rect, paint)
        for (i in 0..7) {
            val x = (i*43f + now%32000L * .008625f) % 276f
            val y = 9f + i*13%48 + 5f*sin((now%6000L)*.0010472f+i)
            paint.color = 0xbbfff6db.toInt()
            c.drawCircle(x,y,1.8f + sin((now%3000L)*.0020944f+i),paint)
        }
        if (f < 1f) layer(c,old,now,1f-f)
        layer(c,current,now,f)
        if (LiveChat.pending>0 || LiveChat.replies>0) {
            paint.color=if(LiveChat.replies>0) pink else yellow
            val y=22f+2f*sin((now%2200L)*.002856f)
            c.drawRoundRect(228f,y-12,266f,y+12,4f,4f,paint)
            paint.color=ink;paint.strokeWidth=3f
            c.drawLine(230f,y-10,247f,y+2,paint);c.drawLine(247f,y+2,264f,y-10,paint)
        }
        c.restore()
    }
    private fun layer(c: Canvas, page: String, now: Long, opacity: Float) {
        if (opacity <= 0f) return
        if (opacity < 1f) c.saveLayerAlpha(rect,(opacity*255).toInt()) else c.save()
        c.translate(0f, (1f-opacity)*9f)
        val p = (now%2400L)/2400f
        val wave = sin(p*6.283185f)
        fun box(x:Float,y:Float,w:Float,h:Float,color:Int,r:Float=5f) {
            paint.color=color; c.drawRoundRect(x,y,x+w,y+h,r,r,paint)
        }
        fun text(s:String,x:Float,y:Float,size:Float,color:Int=white) {
            paint.textSize=size; paint.color=color; c.drawText(s,x,y,paint)
        }
        fun dot(x:Float,y:Float,r:Float,color:Int) {
            paint.color=color; c.drawCircle(x,y,r,paint)
        }
        when (page) {
            "idle", "sleep" -> {
                if (page=="sleep") c.drawColor(0x44202152)
                paint.setShadowLayer(5f,0f,2f,0xff18214a.toInt())
                text(clock,138f,80f,56f)
                text(date,138f,108f,19f)
                if (page=="sleep") {
                    text("z",226f,51f+4*wave,21f); text("Z",244f,32f-4*wave,26f,blue)
                }
                paint.clearShadowLayer()
            }
            "desktop", "code", "files", "capture" -> {
                box(24f,10f,228f,109f,0xf01a2141.toInt(),10f)
                for (i in 0..2) dot(39f+i*13,24f,4f,palette[i])
                box(86f,21f,108f,6f,0xff515b80.toInt())
                box(73f,124f,130f,19f,ink,9f)
                for(i in 0..3) box(91f+i*27,128f,12f,11f,palette[i],3f)
                when(page) {
                    "code" -> {
                        for(i in 0..4) {
                            val y=39f+i*15
                            val x=41f+if(i in 1..3) 16 else 0
                            val w=if(i==4) 116f*p else 55f+((i*37+now/2400L*13)%65)
                            box(x,y,25f,7f,palette[i%4]); box(x+31,y,w,7f,blue)
                            if(i==4) box(x+35+w,y-3,4f,13f,white)
                        }
                    }
                    "files" -> {
                        for(i in 0..1) {
                            val x=42f+i*137; box(x,57f,25f,19f,yellow);box(x,64f,54f,37f,yellow)
                        }
                        box(94f+63*p,58f-18*sin(p*3.14159f),20f,26f,white,2f)
                    }
                    "capture" -> {
                        box(92f,53f,92f,52f,blue,9f);box(114f,42f,48f,18f,blue)
                        dot(138f,78f,22f,ink);dot(138f,78f,12f+3*wave,white)
                        box(38f,38f+70*p,200f,3f,mint)
                    }
                    else -> {
                        for(i in 0..2) {
                            box(40f+68*i,41f,57f,39f,palette[i]);box(42f+68*i,88f,52f,6f,white)
                        }
                        val x=133f+63*wave; val y=66f+13*sin(12.56637f*p)
                        dot(x,y,15f,0x60ffffff); c.save(); c.translate(x,y)
                        paint.color=ink;paint.style=Paint.Style.STROKE;paint.strokeWidth=5f;c.drawPath(pointer,paint)
                        paint.style=Paint.Style.FILL;paint.color=white;c.drawPath(pointer,paint);c.restore()
                    }
                }
            }
            else -> {
                box(25f,14f,226f,118f,0xe5192141.toInt(),18f)
                val y=56f+3*wave
                when(page) {
                    "Paused", "Stopped" -> {
                        box(115f,y-19,if(page=="Paused") 14f else 44f,40f,pink)
                        if (page=="Paused") box(145f,y-19,14f,40f,pink)
                    }
                    "Read", "Done" -> {
                        dot(138f,y,28f,mint); paint.color=ink;paint.strokeWidth=8f
                        c.drawLine(124f,y,134f,y+10,paint);c.drawLine(134f,y+10,153f,y-10,paint)
                        for(i in 0..13) dot(42f+i*14,(p*80+i*23)%80+20,3f,palette[i%4])
                    }
                    "Low battery" -> {
                        box(96f,y-21,80f,42f,white);box(175f,y-9,8f,18f,white)
                        box(101f,y-16,70f,32f,ink);box(105f,y-12,11f+3*wave,24f,pink)
                    }
                    "Incoming call", "Call ended" -> {
                        dot(138f,y,31f+4*wave,0x5582f4cd);dot(138f,y,26f,mint)
                        text("☎",138f,y+13,36f,ink)
                    }
                    "Error" -> { dot(138f,y,26f,pink); text("!",138f,y+15,45f,ink) }
                    "Busy", "Starting" -> for(i in 0..2) dot(108f+i*30,56f+9*sin(6.283185f*p-i),10f,palette[i])
                    else -> text("♥",138f,y+17,53f,pink)
                }
                text(if(page=="Incoming call") "Call" else page,138f,115f,31f)
            }
        }
        c.restore()
    }
}
