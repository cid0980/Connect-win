package com.cid0980.connectwin.overlay

import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.text.InputFilter
import android.view.*
import android.view.inputmethod.EditorInfo
import android.widget.*
import com.cid0980.connectwin.*

/** A separate focusable window, not a replacement for the draggable avatar. */
internal class ChatPanel(private val ctx: Context, private val wm: WindowManager) {
    private val ink = 0xff283650.toInt()
    private val blue = 0xff345d8a.toInt()
    private val rose = 0xff9c3859.toInt()
    private val sky = 0xffe4f1ff.toInt()
    private val blush = 0xffffe3eb.toInt()
    private fun dp(n: Int) = (ctx.resources.displayMetrics.density*n+.5f).toInt()
    private fun bg(color: Int, radius: Int = 16) = GradientDrawable().apply { setColor(color); cornerRadius=dp(radius).toFloat() }
    private fun row() = LinearLayout(ctx).apply { gravity=Gravity.CENTER_VERTICAL }
    private fun label(s:String, size:Float=14f, color:Int=ink) = TextView(ctx).apply {
        text=s; textSize=size; setTextColor(color); setPadding(dp(5),dp(3),dp(5),dp(3))
    }
    private fun button(s:String,fg:Int,bgColor:Int,action:()->Unit) = Button(ctx).apply {
        text=s; isAllCaps=false; setTextColor(fg); textSize=13f; minWidth=0; minimumWidth=0
        minimumHeight=dp(42); minHeight=dp(42); setPadding(dp(4),0,dp(4),0)
        backgroundTintList=null; background=bg(bgColor,13); stateListAnimator=null
        setOnClickListener { action() }
    }
    private fun weight(w:Float=1f) = LinearLayout.LayoutParams(0,-2,w).apply { setMargins(dp(2),dp(2),dp(2),dp(2)) }
    private var root: LinearLayout?=null
    private lateinit var list: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var status: TextView
    private lateinit var pause: Button
    private lateinit var input: EditText

    private var seen=-1L
    private var confirmUntil=0L
    private var checkAt=0L
    private fun toast(text:String) = Toast.makeText(ctx,text,Toast.LENGTH_SHORT).show()
    fun close() {
        val window=root ?: return
        LiveChat.draft=input.text.toString()
        root=null; LiveChat.panelOpen=false
        runCatching { wm.removeViewImmediate(window) }
    }
    private fun send(urgent:Boolean) {
        val text=input.text.toString().trim()
        if (text.isBlank()) { toast("Write a message first"); return }
        try { LiveChat.send(text,urgent) } catch (_:IllegalArgumentException) { toast("Inbox full. Clear history first."); return }
        LiveChat.draft=""; input.text.clear(); tick()
    }
    @Suppress("DEPRECATION")
    fun open() {
        if (root!=null || LiveChat.fullScreen) return
        val window=LinearLayout(ctx).apply {
            orientation=LinearLayout.VERTICAL; background=bg(0xfffffaf4.toInt(),23)
            setPadding(dp(10),dp(8),dp(10),dp(10)); elevation=dp(9).toFloat()
        }
        val head=row()
        head.addView(label("Live chat",19f,ink).apply { typeface=Typeface.DEFAULT_BOLD },weight())
        head.addView(button("⤢",blue,sky) {
            close()
            try {
                ctx.startActivity(android.content.Intent(ctx,MainActivity::class.java)
                    .setAction(MainActivity.OPEN_CHAT)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP))
            } catch (_: Exception) { toast("Open Connect-win → Chat") }
        }.apply { contentDescription="Expand chat"; textSize=20f },dp(42),dp(42))
        head.addView(button("Clear",rose,Color.TRANSPARENT) {
            val now=SystemClock.elapsedRealtime()
            if (now < confirmUntil) {
                LiveChat.clear(); confirmUntil=0L; tick()
            } else {
                confirmUntil=now+4500; toast("Tap Clear again to erase history. Pending urgent messages and pauses stay.")
            }
        },dp(62),dp(42))
        head.addView(button("×",blue,sky) { close() }.apply { contentDescription="Close chat";textSize=22f },dp(42),dp(42))
        window.addView(head)
        status=label("",12f,blue);window.addView(status)
        list=LinearLayout(ctx).apply { orientation=LinearLayout.VERTICAL }
        scroll=ScrollView(ctx).apply { addView(list); isVerticalScrollBarEnabled=true }
        window.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        val controls=row()
        pause=button("Pause",blue,sky) {
            if (LiveChat.held) {
                if (!LiveChat.resume()) toast("Waiting for the agent to read your urgent message")
            } else LiveChat.hold(false)
            tick()
        }
        controls.addView(pause,weight());controls.addView(button("Stop automation",rose,blush) { LiveChat.hold(true);tick() },weight(1.45f))
        window.addView(controls)
        input=EditText(ctx).apply {
            hint="Message the agent…"; setHintTextColor(0xff65748a.toInt());setTextColor(ink);textSize=15f
            background=bg(Color.WHITE,12);setPadding(dp(12),dp(8),dp(12),dp(8));minHeight=dp(46);maxLines=2
            filters=arrayOf(InputFilter.LengthFilter(2000));imeOptions=EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setText(LiveChat.draft);setSelection(length())
        }
        window.addView(input,LinearLayout.LayoutParams(-1,-2))
        val actions=row()
        actions.addView(button("Urgent + pause",rose,blush) {send(true)},weight(1.4f))
        actions.addView(button("Send",Color.WHITE,blue) {send(false)},weight()); window.addView(actions)
        val bounds=wm.currentWindowMetrics.bounds
        val params=WindowManager.LayoutParams(minOf(dp(380),bounds.width()-dp(20)),minOf(dp(460),bounds.height()-dp(60)),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_SECURE,PixelFormat.TRANSLUCENT).apply {
            gravity=Gravity.TOP or Gravity.CENTER_HORIZONTAL;y=dp(12)
            softInputMode=WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
        }
        window.setOnKeyListener { _,key,event ->
            if (key==KeyEvent.KEYCODE_BACK && event.action==KeyEvent.ACTION_UP) { close();true } else false
        }
        LiveChat.panelOpen=true
        try { wm.addView(window,params) } catch (_:Exception) { LiveChat.panelOpen=false;toast("Couldn't open live chat");return }
        root=window;seen=-1L;tick()
    }
    fun tick() {
        if (root==null) return
        if (CallPause.active || ctx.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked ||
            !ctx.getSystemService(android.os.PowerManager::class.java).isInteractive) {close();return}
        val now=SystemClock.elapsedRealtime()
        if (now<checkAt && seen==LiveChat.revision) return
        checkAt=now+1000
        status.text=when {
            LiveChat.state()=="stopped" -> "Stopped · New actions blocked"
            LiveChat.urgent() -> "Paused · Waiting for agent acknowledgement"
            LiveChat.held -> "Paused · Only you can resume"
            !BridgeState.snapshot.value.running -> "Offline · Messages saved here"
            else -> "Agent: ${AgentActivity.snapshot(now).state}  ·  ${LiveChat.pending} unread"
        }
        pause.text=if(LiveChat.held) "Resume" else "Pause"
        if (seen==LiveChat.revision) return
        seen=LiveChat.revision
        val rows=LiveChat.display();list.removeAllViews()
        if (rows.isEmpty()) list.addView(label("Messages arrive on the agent’s next check. Urgent also pauses phone actions immediately.",14f))
        for (e in rows) {
            val bubble=LinearLayout(ctx).apply {
                orientation=LinearLayout.VERTICAL;setPadding(dp(7),dp(4),dp(7),dp(4))
                background=bg(if(e.agent) Color.WHITE else if(e.urgent) blush else sky)
            }
            bubble.addView(label(e.text,15f))
            val receipt=when {e.agent -> "Agent";e.read -> "Read";e.delivered -> "Delivered";else -> "Pending"}
            bubble.addView(label((if(e.urgent) "Urgent  ·  " else "")+receipt,11f,if(e.urgent) rose else blue))
            list.addView(bubble,LinearLayout.LayoutParams(-2,-2).apply {
                gravity=if(e.agent) Gravity.START else Gravity.END
                setMargins(if(e.agent) 0 else dp(26),dp(4),if(e.agent) dp(26) else 0,dp(4))
            })
        }
        scroll.post {input.requestFocus();scroll.scrollTo(0,list.height)}
    }
}
