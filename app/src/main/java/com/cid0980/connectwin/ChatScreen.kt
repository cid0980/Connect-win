package com.cid0980.connectwin

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.text.*
import android.text.style.*
import android.view.*
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import java.text.SimpleDateFormat
import java.util.*

/** The activity and floating window use the very same LiveChat store and hold gate. */
internal class ChatScreen(private val ctx: MainActivity, private val collapse: () -> Unit) {
    private val dark = ctx.resources.configuration.uiMode and 0x30 == Configuration.UI_MODE_NIGHT_YES
    private fun tone(light:String,night:String) = Color.parseColor(if (dark) night else light)
    private val paper=ctx.getColor(R.color.cw_canvas)
    private val surface=ctx.getColor(R.color.cw_surface)
    private val blue=ctx.getColor(R.color.cw_ribbon)
    private val berry=ctx.getColor(R.color.cw_blush)
    private val ink=tone("#26344A","#F5F2EE")
    private val muted=tone("#606F80","#B8C5D8")
    private val line=tone("#E8E3DF","#343E50")
    private val sky=tone("#E4F0F7","#2D4258")
    private val rose=tone("#FCE6EA","#503340")
    private val pine=tone("#17644F","#91E5C5")
    private val fill=-1
    private val wrap=-2
    private fun dp(i:Int)=(ctx.resources.displayMetrics.density*i+.5f).toInt()
    private fun rounded(c:Int,r:Int,edge:Boolean=false)=GradientDrawable().apply {
        setColor(c);cornerRadius=dp(r).toFloat();if(edge)setStroke(dp(1),line)
    }
    private fun params(w:Int=fill,h:Int=wrap,weight:Float=0f)=LinearLayout.LayoutParams(w,h,weight)
    private fun flex()=params(0,wrap,1f)
    private fun row()=LinearLayout(ctx).apply {gravity=Gravity.CENTER_VERTICAL}
    private fun col()=LinearLayout(ctx).apply {orientation=LinearLayout.VERTICAL}
    private fun label(s:CharSequence,size:Float=15f,c:Int=ink,strong:Boolean=false)=TextView(ctx).apply {
        text=s;textSize=size;setTextColor(c);if(strong)typeface=Typeface.DEFAULT_BOLD
        setLineSpacing(dp(2).toFloat(),1f)
    }
    private fun icon(id:Int,title:String,action:()->Unit)=ImageButton(ctx).apply {
        contentDescription=title;setImageResource(id);background=null;setColorFilter(ink)
        layoutParams=params(dp(43),dp(44));setOnClickListener {action()}
    }
    private fun avatar(size:Int)=ImageView(ctx).apply {
        setImageResource(R.drawable.ribbon_mark);background=rounded(sky,size/3);clipToOutline=true
        layoutParams=params(dp(size),dp(size));scaleType=ImageView.ScaleType.CENTER_CROP
    }
    private fun button(s:String,id:Int,c:Int,fg:Int,action:()->Unit)=label(s,13f,fg,true).apply {
        gravity=Gravity.CENTER;minHeight=dp(44);background=rounded(c,16,c==surface)
        setCompoundDrawablesRelativeWithIntrinsicBounds(id,0,0,0);compoundDrawableTintList=ColorStateList.valueOf(fg)
        compoundDrawablePadding=dp(3);setPadding(dp(8),dp(4),dp(8),dp(4))
        isFocusable=true;setOnClickListener {action()}
    }
    private fun toast(s:String)=Toast.makeText(ctx,s,Toast.LENGTH_SHORT).show()
    private fun copy(s:String) {
        ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Chat message",s))
        if (android.os.Build.VERSION.SDK_INT<33) toast("Copied")
    }
    private fun confirm(title:String,message:String,action:()->Unit) {
        AlertDialog.Builder(ctx).setTitle(title).setMessage(message).setNegativeButton("Cancel",null)
            .setPositiveButton("Delete") { _,_->action();refresh() }.show()
    }
    val root=col()
    private val status=label("",12f,pine)
    private val list=col()
    private val scroll=ScrollView(ctx)
    private val statusCard=col()
    private val search=EditText(ctx)
    private val input=EditText(ctx)
    private val jump=label("New messages ↓",13f,blue,true)
    private val pause=button("Pause",R.drawable.ic_pause,sky,blue) {
        if (LiveChat.held) {
            if (!LiveChat.resume()) toast("Wait for the urgent message to be acknowledged")
        } else LiveChat.hold(false)
        refresh()
    }
    private var visible=false
    private var revision=-1L
    private var query=""
    private var lastTask=""
    private var welcomeVisible=false
    private var follow=true
    private val time=android.text.format.DateFormat.getTimeFormat(ctx)
    private val day=SimpleDateFormat("EEE, d MMM yyyy",Locale.getDefault())
    private fun focusInput() {
        input.requestFocus();input.setSelection(input.length());input.post {
            ctx.getSystemService(InputMethodManager::class.java).showSoftInput(input,InputMethodManager.SHOW_IMPLICIT)
        }
    }
    init {
        val side=maxOf(dp(12),(ctx.resources.displayMetrics.widthPixels-dp(680))/2)
        root.setBackgroundColor(paper)
        val head=row().apply {setBackgroundColor(surface);setPadding(side,dp(8),side,dp(8))}
        head.addView(avatar(44));head.addView(col().apply {
            setPadding(dp(10),0,0,0);addView(label("Mahiru",19f,ink,true));addView(status)
        },flex())
        head.addView(icon(R.drawable.ic_search,"Search chat") { toggleSearch() })
        head.addView(icon(R.drawable.ic_collapse,"Open floating chat",collapse))
        val more=icon(R.drawable.ic_more,"Chat options") {}
        more.setOnClickListener {
            PopupMenu(ctx,more).apply {
                menu.add("Jump to latest");menu.add("Clear chat history")
                setOnMenuItemClickListener { item ->
                    if(item.title=="Jump to latest") latest() else confirm("Clear chat history?","Delete all messages, including unread ones? Automation holds stay in place.") { LiveChat.clear() }
                    true
                }
            }.show()
        }
        head.addView(more);root.addView(head);root.addView(View(ctx).apply{setBackgroundColor(line)},params(fill,dp(1)))
        search.apply {
            hint="Search messages";setTextColor(ink);setHintTextColor(muted);setSingleLine();visibility=View.GONE
            setPadding(side,dp(8),side,dp(8));addTextChangedListener(object:TextWatcher {
                override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int) {}
                override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int) {}
                override fun afterTextChanged(s:Editable?) {query=s.toString().trim();revision=-1;refresh()}
            })
        }
        root.addView(search)
        val thread=col();thread.addView(list);thread.addView(statusCard)
        scroll.apply {
            addView(thread);setPadding(side,dp(8),side,dp(12));clipToPadding=false
            setOnScrollChangeListener { _,_,_,_,_ -> follow=!canScrollVertically(1) }
            addOnLayoutChangeListener { _,_,_,_,_,_,_,_,_-> if (follow && visible && query.isEmpty()) bottom() }
        }
        root.addView(scroll,params(fill,0,1f))
        jump.apply {visibility=View.GONE;gravity=Gravity.CENTER;minHeight=dp(34);setOnClickListener { latest() }}
        root.addView(jump)
        val controls=row().apply {setPadding(side-dp(3),dp(3),side-dp(3),dp(4))}
        val stop=button("Stop",R.drawable.ic_stop,surface,berry) {LiveChat.hold(true);refresh()}
        stop.contentDescription="Stop automation"
        val urgent=button("Urgent",R.drawable.ic_bolt,rose,berry) {send(true)}
        urgent.contentDescription="Send urgent message and pause automation"
        for (button in listOf(pause,stop,urgent)) controls.addView(button,flex().apply {setMargins(dp(3),0,dp(3),0)})
        root.addView(controls)
        val compose=row().apply { background=rounded(surface,22,true);setPadding(dp(13),dp(4),dp(5),dp(4)) }
        input.apply {
            hint="Message Mahiru…";setTextColor(ink);setHintTextColor(muted);background=null
            minHeight=dp(44);maxLines=4;textSize=16f;setSingleLine(false);maxLines=4
            filters=arrayOf(android.text.InputFilter.LengthFilter(2000));imeOptions=EditorInfo.IME_FLAG_NO_EXTRACT_UI
        }
        compose.addView(input,flex());compose.addView(icon(R.drawable.ic_send,"Send message") {send(false)}.apply {
            background=rounded(blue,24);setColorFilter(surface)
        })
        root.addView(compose,params().apply {setMargins(side,dp(4),side,dp(10))})
    }
    fun enter() {
        visible=true;LiveChat.fullScreen=true
        input.setText(LiveChat.draft);input.setSelection(input.length())
        revision=-1;follow=true;refresh()
    }
    fun leave() {
        if(visible) LiveChat.draft=input.text.toString()
        visible=false;LiveChat.fullScreen=false
    }
    private fun toggleSearch() {
        if(search.visibility==View.VISIBLE) {
            search.visibility=View.GONE;search.text.clear();search.clearFocus()
            ctx.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(search.windowToken,0)
            follow=true;bottom()
        } else {
            search.visibility=View.VISIBLE;search.requestFocus();search.post {ctx.getSystemService(InputMethodManager::class.java).showSoftInput(search,InputMethodManager.SHOW_IMPLICIT)}
        }
    }
    private fun bottom() {scroll.post {if(visible && follow && (!welcomeVisible || statusCard.childCount!=0)) scroll.scrollTo(0,list.height+statusCard.height+dp(36))}}
    fun latest() {
        if(search.visibility==View.VISIBLE)toggleSearch()
        follow=true;bottom()
    }
    private fun send(urgent:Boolean) {
        val s=input.text.toString().trim()
        if(s.isEmpty()) {toast(if(urgent) "Write a message first, or use Pause" else "Write a message first");return}
        try {LiveChat.send(s,urgent)} catch (_:IllegalArgumentException) {toast("Inbox full. Clear old messages first.");return}
        input.text.clear();LiveChat.draft="";latest();refresh()
    }
    private fun welcome() {
        val hour=Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val whenText=when(hour) { in 5..11->"morning";in 12..16->"afternoon";else->"evening" }
        val picture=ImageView(ctx).apply {
            setImageResource(R.drawable.greeting);background=rounded(sky,90);clipToOutline=true;scaleType=ImageView.ScaleType.CENTER_CROP
        }
        list.addView(picture,params(dp(152),dp(152)).apply {gravity=Gravity.CENTER;topMargin=dp(20)})
        list.addView(label("Good $whenText, Cid.",24f).apply {typeface=Typeface.create("serif",Typeface.BOLD);gravity=Gravity.CENTER;setPadding(0,dp(18),0,dp(6))})
        list.addView(label("What would you like to do today?",15f,muted).apply {gravity=Gravity.CENTER;setPadding(0,0,0,dp(18))})
        for ((title,id) in listOf("Check my phone" to R.drawable.ic_phone,"Check my laptop" to R.drawable.ic_pc,"Organize my files" to R.drawable.ic_folder,"Review a project" to R.drawable.ic_code)) {
            list.addView(button(title,id,surface,ink) {input.setText(title);focusInput()}.apply {
                gravity=Gravity.START or Gravity.CENTER_VERTICAL;compoundDrawablePadding=dp(12);compoundDrawableTintList=ColorStateList.valueOf(blue)
                setPadding(dp(17),dp(9),dp(12),dp(9))
            },params().apply {setMargins(dp(16),dp(5),dp(16),dp(3))})
        }
    }
    private fun reply(e:ChatInbox.Entry) {
        if(search.visibility==View.VISIBLE)toggleSearch()
        val quote=ChatFormat.quote(e.text)
        if (quote.length+input.length()>2000) {toast("Not enough room for the quote");return}
        input.text.insert(0,quote);focusInput()
    }
    private fun menu(anchor:View,e:ChatInbox.Entry) {
        PopupMenu(ctx,anchor).apply {
            menu.add("Copy");menu.add("Reply")
            if(!e.urgent || e.read) menu.add("Delete")
            setOnMenuItemClickListener { item->
                when(item.title.toString()) {
                    "Copy"->copy(e.text)
                    "Reply"->reply(e)
                    "Delete"->confirm("Delete this message?","This removes it from both chat views.") {LiveChat.delete(e.id)}
                };true
            }
        }.show()
    }
    private fun message(e:ChatInbox.Entry) {
        val row=row().apply {gravity=Gravity.TOP or if(e.agent) Gravity.START else Gravity.END}
        if(e.agent) row.addView(avatar(32))
        val card=col().apply {
            background=rounded(if(e.agent)surface else rose,18,e.agent)
            setPadding(dp(13),dp(10),dp(13),dp(6));setOnLongClickListener { menu(this,e);true }
        }
        val max=minOf(dp(540),ctx.resources.displayMetrics.widthPixels-dp(76))
        for(block in ChatFormat.blocks(e.text)) {
            if(block.language==null) {
                val lines=block.text.lines()
                val table=lines.size>=2 && lines[0].contains('|') && lines[1].contains('|') &&
                    lines[1].trim().trim('|').split('|').all { it.trim().matches(Regex(":?-{3,}:?")) }
                if(table) {
                    val grid=TableLayout(ctx)
                    lines.forEachIndexed { i,s ->
                        if(i!=1) {
                            val rowView=TableRow(ctx)
                            s.trim().trim('|').split('|').take(12).forEach { cell ->
                                rowView.addView(label(markdown(cell.trim()),14f,if(i==0)blue else ink,i==0).apply {
                                    setPadding(dp(7),dp(5),dp(7),dp(5));maxWidth=dp(220)
                                    if(i==0)setBackgroundColor(sky)
                                })
                            }
                            grid.addView(rowView)
                        }
                    }
                    card.addView(HorizontalScrollView(ctx).apply { addView(grid) },params(max-dp(26),wrap))
                } else card.addView(label(markdown(block.text)).apply {maxWidth=max-dp(26);setOnLongClickListener {menu(this,e);true}})
            } else {
                val code=col().apply {background=rounded(paper,11);setPadding(dp(8),0,dp(8),dp(8))}
                val top=row();top.addView(label(block.language,12f,blue,true),flex())
                top.addView(icon(R.drawable.ic_copy,"Copy code") {copy(block.text)});code.addView(top)
                val content=label(highlight(block.text),13f).apply {typeface=Typeface.MONOSPACE;setTextIsSelectable(true)}
                code.addView(HorizontalScrollView(ctx).apply {addView(content)})
                card.addView(code,params(max-dp(26),wrap).apply {topMargin=dp(5)})
            }
        }
        val footer=row()
        val receipt=when {e.agent->"";e.read->"  ·  Read  ✓✓";e.delivered->"  ·  Delivered  ✓";else->"  ·  Pending"}
        footer.addView(label((if(e.urgent)"Urgent  ·  " else "")+time.format(Date(e.time))+receipt,11f,if(e.agent)muted else berry).apply {
            setPadding(0,dp(5),0,dp(4));gravity=if(e.agent) Gravity.START else Gravity.END
        },params(wrap,wrap,1f))
        if(e.agent) {
            footer.addView(icon(R.drawable.ic_copy,"Copy message") {copy(e.text)},params(dp(36),dp(36)))
            footer.addView(icon(R.drawable.ic_reply,"Reply") {reply(e)},params(dp(36),dp(36)))
        }
        card.addView(footer,params(fill,wrap));row.addView(card,params(wrap,wrap).apply {marginStart=if(e.agent)dp(8) else dp(36);marginEnd=if(e.agent)dp(8) else 0})
        list.addView(row,params().apply {topMargin=dp(12)})
    }
    private fun markdown(raw:String):CharSequence {
        val out=SpannableStringBuilder()
        for((i,source) in raw.lines().withIndex()) {
            if(i>0)out.append('\n')
            val start=out.length
            val heading=source.startsWith("# ") || source.startsWith("## ") || source.startsWith("### ")
            val lineText=when {
                heading -> source.substringAfter(' ')
                source.startsWith("- ") || source.startsWith("* ")->"•  "+source.drop(2)
                source.startsWith("> ")->"┃ "+source.drop(2)
                else->source
            }
            var cursor=0
            for(token in inline.findAll(lineText)) {
                out.append(lineText.substring(cursor,token.range.first));val pos=out.length
                val code=token.value.startsWith('`');val n=if(code)1 else 2
                out.append(token.value.drop(n).dropLast(n))
                out.setSpan(if(code)TypefaceSpan("monospace") else StyleSpan(Typeface.BOLD),pos,out.length,33)
                if(code)out.setSpan(ForegroundColorSpan(blue),pos,out.length,33)
                cursor=token.range.last+1
            }
            out.append(lineText.substring(cursor))
            if(heading && out.length>start){out.setSpan(StyleSpan(Typeface.BOLD),start,out.length,33);out.setSpan(RelativeSizeSpan(1.17f),start,out.length,33)}
            if(source.startsWith("> "))out.setSpan(ForegroundColorSpan(blue),start,out.length,33)
        }
        return out
    }
    private val inline=Regex("`[^`]+`|\\*\\*[^*]+\\*\\*")
    private val syntax=Regex("\\b(fun|val|var|if|else|return|def|class|import|const|true|false|null|function|for|in|let|print)\\b|\\b[0-9]+\\b")
    private fun highlight(s:String)=SpannableString(s).apply {
        syntax.findAll(s).forEach {setSpan(ForegroundColorSpan(if(it.value.first().isDigit())pine else berry),it.range.first,it.range.last+1,33)}
    }
    private fun task(a:AgentActivityTracker.Snapshot,online:Boolean) {
        val steps=AgentActivity.steps()
        val key="${a.state}:${a.message}:$online:${LiveChat.held}:${CallPause.active}:$steps:${query.isEmpty()}"
        if(key==lastTask)return
        lastTask=key;statusCard.removeAllViews()
        if(!online || LiveChat.held || CallPause.active || a.state=="idle" || query.isNotEmpty())return
        val details=col().apply {background=rounded(surface,16,true);setPadding(dp(14),dp(10),dp(14),dp(10))}
        val header=row();header.addView(label(a.message,14f,ink,true),flex());details.addView(header)
        if(steps!=null) {
            header.addView(label("${steps.completed} of ${steps.labels.size}",12f,blue,true))
            details.addView(ProgressBar(ctx,null,android.R.attr.progressBarStyleHorizontal).apply {
                max=steps.labels.size;progress=steps.completed;progressTintList=ColorStateList.valueOf(blue)
            })
            for((i,title) in steps.labels.withIndex()) details.addView(label((if(i<steps.completed)"✓  " else "○  ")+title,13f,if(i<steps.completed)pine else muted))
        } else if(a.state=="working") details.addView(ProgressBar(ctx,null,android.R.attr.progressBarStyleHorizontal).apply {isIndeterminate=true;indeterminateTintList=ColorStateList.valueOf(blue)})
        statusCard.addView(details,params().apply {setMargins(dp(40),dp(10),dp(4),0)})
        if(follow)bottom()
    }
    fun refresh() {
        if(!visible)return
        val online=BridgeState.snapshot.value.copyUrl()!=null
        val a=AgentActivity.snapshot(SystemClock.elapsedRealtime())
        val title=when {
            CallPause.active->"Paused for call"
            LiveChat.state()=="stopped"->"Automation stopped"
            LiveChat.urgent()->"Awaiting acknowledgement"
            LiveChat.held->"Paused locally"
            !online->"Offline · Messages saved"
            a.state=="working"->"●  Agent working"
            a.state=="paused"->"Agent paused"
            else->"●  Bridge connected"
        }
        if(status.text!=title){status.text=title;status.setTextColor(if(online && !LiveChat.held)pine else muted)}
        val action=if(LiveChat.held)"Resume" else "Pause"
        if(pause.text!=action){pause.text=action;pause.setCompoundDrawablesRelativeWithIntrinsicBounds(if(LiveChat.held)R.drawable.ic_play else R.drawable.ic_pause,0,0,0)}
        task(a,online)
        val read=ctx.hasWindowFocus() && query.isEmpty() && follow && !ctx.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked
        if(revision==LiveChat.revision && !(read && LiveChat.replies>0))return
        revision=LiveChat.revision
        val rows=LiveChat.display(read).filter {ChatFormat.matches(it.text,query)}
        jump.visibility=if(LiveChat.replies>0) View.VISIBLE else View.GONE
        val y=scroll.scrollY
        welcomeVisible=rows.isEmpty() && query.isEmpty()
        list.removeAllViews()
        if(rows.isEmpty()) {
            if(query.isEmpty())welcome() else list.addView(label("No messages found",15f,muted).apply {gravity=Gravity.CENTER;setPadding(0,dp(40),0,0)})
        }
        val today=day.format(Date());var last=""
        for(e in rows) {
            val date=day.format(Date(e.time))
            if(date!=last){last=date;list.addView(label(if(date==today)"Today" else date,12f,muted,true).apply {gravity=Gravity.CENTER;setPadding(0,dp(10),0,0)})}
            message(e)
        }
        if(query.isNotEmpty())scroll.post {scroll.scrollTo(0,0)}
        else if(rows.isEmpty() && a.state=="idle")scroll.post {scroll.scrollTo(0,0)}
        else if(follow)bottom() else scroll.post {scroll.scrollTo(0,y)}
    }
}
