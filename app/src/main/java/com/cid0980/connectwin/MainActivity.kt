package com.cid0980.connectwin

import android.Manifest
import android.content.res.ColorStateList
import android.graphics.drawable.RippleDrawable
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.cid0980.connectwin.R
import com.cid0980.connectwin.overlay.MahiruOverlayService
import com.cid0980.connectwin.overlay.OverlayPermission
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    companion object { const val OPEN_CHAT = "com.cid0980.connectwin.OPEN_CHAT" }
    private lateinit var selectPage: (Int) -> Unit
    private lateinit var chatScreen: ChatScreen
    private lateinit var chatTab: TextView
    private var foreground = false
    private val chatPulse = object : Runnable {
        override fun run() {
            if (!foreground) return
            val count = LiveChat.replies
            val title = if (count == 0) "Chat" else "Chat • ${minOf(count,99)}"
            if (chatTab.text.toString() != title) chatTab.text = title
            if (pageIndex == 2) chatScreen.refresh()
            chatTab.postDelayed(this, 500L)
        }
    }
    // Some phones filter outside notifications. Observe the original event
    // in our window too, without stealing it from buttons or scroll views.
    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN && pageIndex != 2) {
            MahiruOverlayService.appDown(event)
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == OPEN_CHAT) selectPage(2)
    }
    override fun onPause() {
        foreground = false
        chatTab.removeCallbacks(chatPulse)
        if (pageIndex == 2) chatScreen.leave()
        super.onPause()
    }
    private lateinit var tvStatusBadge: TextView
    private lateinit var btnCopy: Button
    private lateinit var tvTunnelUrl: TextView
    private lateinit var tvToken: TextView
    private lateinit var tvStats: TextView
    private lateinit var btnStartStop: Button
    private lateinit var permsContainer: LinearLayout
    private lateinit var tvAudit: TextView
    private lateinit var etNamedToken: EditText
    private lateinit var etCustomHost: EditText

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshPermissionsUi()
    }

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            com.cid0980.connectwin.realtime.ScreenCaptureService.start(this, result.resultCode, data, 720, 30)
            Toast.makeText(this, "Fast capture enabled", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Screen capture consent denied", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BridgeState.init(this)
        pageIndex = savedInstanceState?.getInt("page") ?: if (intent.action == OPEN_CHAT) 2 else 0
        setContentView(buildUi())
        observeState()
    }

    override fun onStop() {
        MahiruOverlayService.stopPreview()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        if (pageIndex == 2) chatScreen.enter()
        chatPulse.run()
        refreshPermissionsUi()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // All screens share the same native controls and callbacks as before.
    private val night get() = resources.configuration.uiMode and 0x30 == 0x20
    private fun tone(day: String, dark: String) = Color.parseColor(if (night) dark else day)
    private val paper get() = tone("#FAF7F3", "#151923")
    private val surface get() = tone("#FFFFFF", "#202735")
    private val ink get() = tone("#26344A", "#F5F2EE")
    private val muted get() = tone("#566779", "#B8C5D8")
    private val border get() = tone("#E8E3DF", "#343E50")
    private val sky get() = tone("#E4F0F7", "#2D4258")
    private val blue get() = tone("#305F86", "#A6D6F6")
    private val rose get() = tone("#FCE6EA", "#503340")
    private val berry get() = tone("#953956", "#FFB8CD")
    private val mint get() = tone("#D7F2E6", "#1C463F")
    private val pine get() = tone("#17644F", "#91E5C5")
    private val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
    private val fill = ViewGroup.LayoutParams.MATCH_PARENT
    private var pageIndex = 0
    private lateinit var heroStatus: TextView
    private lateinit var heroCount: TextView

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("page", pageIndex)
        super.onSaveInstanceState(outState)
    }

    private fun rounded(color: Int, radius: Int = 15, edge: Int? = null) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(color)
        if (edge != null) setStroke(dp(1), edge)
    }

    private fun makeCard() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(surface, 22, border)
        setPadding(dp(17), dp(17), dp(17), dp(17))
        layoutParams = LinearLayout.LayoutParams(fill, wrap).apply { bottomMargin = dp(14) }
    }

    private fun label(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private fun heading(value: String, icon: Int = 0) = label(value, 18f, ink, true).apply {
        isAccessibilityHeading = true
        setPadding(0, 0, 0, dp(10))
        if (icon != 0) {
            setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
            compoundDrawableTintList = ColorStateList.valueOf(blue)
            compoundDrawablePadding = dp(8)
        }
    }

    private fun styleButton(b: Button, bg: Int, fg: Int) {
        b.backgroundTintList = null
        b.background = RippleDrawable(ColorStateList.valueOf(0x276881A9), rounded(bg), null)
        b.setTextColor(fg)
        b.compoundDrawableTintList = ColorStateList.valueOf(fg)
    }

    private fun makeButton(label: String, bg: Int = sky, fg: Int = blue, icon: Int = 0,
                           onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        stateListAnimator = null
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        minWidth = 0
        minimumWidth = 0
        minHeight = dp(48)
        minimumHeight = dp(48)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        if (icon != 0) {
            setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
            compoundDrawablePadding = dp(6)
        }
        styleButton(this, bg, fg)
        layoutParams = LinearLayout.LayoutParams(fill, wrap).apply { topMargin = dp(8) }
        setOnClickListener { onClick() }
    }

    private fun hero(companion: Boolean): View {
        val block = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(146)
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                if (companion) intArrayOf(rose, tone("#FFF0DC", "#373044"))
                else intArrayOf(sky, tone("#F6E8EE", "#3C3449"))).apply { cornerRadius = dp(24).toFloat() }
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(fill, wrap).apply { bottomMargin = dp(14) }
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(19), dp(18), 0, dp(18))
            layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
        }
        col.addView(label(if (companion) "COMPANION" else "MOBILE BRIDGE", 11f,
            if (companion) berry else blue, true).apply { letterSpacing = .12f })
        val title = label(if (companion) "Mahiru" else "Offline", 26f, ink, true).apply {
            typeface = Typeface.create("serif", Typeface.BOLD)
            setPadding(0, dp(6), 0, dp(4))
        }
        val subtitle = label(if (companion) "Voice & reactions" else "0 requests", 13f, muted)
        if (!companion) { heroStatus = title; heroCount = subtitle }
        col.addView(title); col.addView(subtitle); block.addView(col)
        block.addView(ImageView(this).apply {
            setImageResource(if (companion) R.drawable.greeting else R.drawable.portrait)
            scaleType = ImageView.ScaleType.FIT_END
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = LinearLayout.LayoutParams(dp(if (resources.configuration.screenWidthDp < 355) 104 else 136), dp(150)).apply {
                gravity = Gravity.BOTTOM
                marginEnd = dp(5)
            }
        })
        return block
    }

    private fun shell(pages: List<LinearLayout>): View {
        val outer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(paper) }
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(14))
        }
        header.addView(ImageView(this).apply {
            setImageResource(R.drawable.ribbon_mark)
            background = rounded(Color.parseColor("#FFF6E9"), 14)
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46)).apply { marginEnd = dp(11) }
        })
        header.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
            addView(label("Connect-win", 21f, ink, true))
            addView(label("v${BridgeState.VERSION}", 12f, muted))
        })
        tvStatusBadge = label("STOPPED", 11f, muted, true).apply {
            setPadding(dp(11), dp(6), dp(11), dp(6))
            background = rounded(surface, 18)
        }
        header.addView(tvStatusBadge); outer.addView(header)
        val stack = android.widget.FrameLayout(this)
        val scrolls = pages.map { body ->
            ScrollView(this).apply {
                isFillViewport = true
                val inset = maxOf(dp(16), (resources.displayMetrics.widthPixels - dp(640)) / 2)
                body.setPadding(inset, dp(3), inset, dp(22))
                addView(body)
                stack.addView(this)
            }
        }
        chatScreen = ChatScreen(this) {
            if (!OverlayPermission.has(this)) OverlayPermission.request(this)
            else {
                selectPage(0)
                MahiruOverlayService.start(this, chat = true)
                moveTaskToBack(true)
            }
        }
        stack.addView(chatScreen.root, android.widget.FrameLayout.LayoutParams(fill, fill))
        val screens = mutableListOf<View>().apply { addAll(scrolls); add(2,chatScreen.root) }
        outer.addView(stack, LinearLayout.LayoutParams(fill, 0, 1f))
        val navDivider = View(this).apply { setBackgroundColor(border) }
        outer.addView(navDivider, LinearLayout.LayoutParams(fill, dp(1)))
        val nav = LinearLayout(this).apply {
            setBackgroundColor(surface)
            setPadding(dp(6), dp(7), dp(6), dp(7))
            gravity = Gravity.CENTER_VERTICAL
        }
        val tabs = listOf("Bridge" to R.drawable.ic_bridge, "Mahiru" to R.drawable.ic_mahiru,
            "Chat" to R.drawable.ic_chat, "Access" to R.drawable.ic_access, "Settings" to R.drawable.ic_settings).map { (name, icon) ->
            label(name, 12f, muted, true).apply {
                gravity = Gravity.CENTER
                setCompoundDrawablesRelativeWithIntrinsicBounds(0, icon, 0, 0)
                compoundDrawablePadding = dp(3)
                setPadding(0, dp(10), 0, dp(10))
                isFocusable = true
                nav.addView(this, LinearLayout.LayoutParams(0, wrap, 1f).apply { marginStart = dp(2); marginEnd = dp(2) })
            }
        }
        // adjustResize keeps the composer above the IME. Hide only Chat's tab strip
        // while typing or searching; focus alone stays true after Back dismisses the IME.
        fun updateNavigation() {
            val ime = outer.rootWindowInsets
            val typing = pageIndex == 2 && ime != null &&
                ime.isVisible(android.view.WindowInsets.Type.ime()) &&
                ime.getInsets(android.view.WindowInsets.Type.ime()).bottom > 0
            val visibility = if (typing) View.GONE else View.VISIBLE
            if (nav.visibility != visibility) {
                nav.visibility = visibility
                navDivider.visibility = visibility
            }
        }
        outer.setOnApplyWindowInsetsListener { view, insets ->
            updateNavigation()
            view.onApplyWindowInsets(insets)
        }
        // Some decor layouts consume IME insets before dispatch to child views.
        outer.viewTreeObserver.addOnGlobalLayoutListener { updateNavigation() }
        fun select(index: Int) {
            if (pageIndex == 1 && index != 1) MahiruOverlayService.stopPreview()
            if (pageIndex == 2 && index != 2) chatScreen.leave()
            header.visibility = if (index == 2) View.GONE else View.VISIBLE
            if (index == 2) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            pageIndex = index
            updateNavigation()
            tabs.forEachIndexed { i, tab ->
                val active = i == index
                val tint = if (!active) muted else if (i == 1) berry else blue
                tab.isSelected = active
                tab.background = rounded(if (!active) Color.TRANSPARENT else if (i == 1) rose else sky, 17)
                tab.setTextColor(tint)
                tab.compoundDrawableTintList = ColorStateList.valueOf(tint)
                screens[i].visibility = if (active) View.VISIBLE else View.GONE
            }
            if (index == 2 && foreground) chatScreen.enter()
        }
        tabs.forEachIndexed { i, tab -> tab.setOnClickListener {
            if (i != pageIndex) {
                getSystemService(android.view.inputmethod.InputMethodManager::class.java).hideSoftInputFromWindow(tab.windowToken, 0)
                currentFocus?.clearFocus()
                select(i)
            } else if (i == 2) chatScreen.latest() else (screens[i] as ScrollView).smoothScrollTo(0, 0)
        } }
        chatTab = tabs[2]
        selectPage = ::select
        select(pageIndex.coerceIn(0, tabs.lastIndex))
        outer.addView(nav)
        return outer
    }

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private fun buildUi(): View {
        fun page() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val bridge = page()
        val companionPage = page()
        val access = page()
        val settings = page()
        bridge.addView(hero(false))
        companionPage.addView(hero(true))
        access.addView(heading("Phone access", R.drawable.ic_access))
        settings.addView(heading("Settings", R.drawable.ic_settings))
        val connCard = makeCard()
        connCard.addView(heading("Connection", R.drawable.ic_bridge))
        tvTunnelUrl = TextView(this).apply {
            text = "Tunnel URL: Not running"
            setLineSpacing(dp(2).toFloat(), 1f)
            textSize = 14f
            typeface = Typeface.MONOSPACE
            setTextColor(blue)
            setTextIsSelectable(true)
        }
        tvToken = TextView(this).apply {
            text = "Token: ${BridgeState.getOrCreateToken(this@MainActivity)}"
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setTextColor(ink)
            setPadding(0, dp(10), 0, dp(10))
            setTextIsSelectable(true)
        }
        tvStats = TextView(this).apply {
            text = "Port: 127.0.0.1:${BridgeState.HTTP_PORT} · Requests: 0"
            textSize = 12f
            setTextColor(muted)
            setPadding(0, 0, 0, dp(12))
        }
        connCard.addView(tvTunnelUrl)
        connCard.addView(tvToken)
        connCard.addView(tvStats)

        btnStartStop = makeButton("Start Bridge & Tunnel", blue, surface, R.drawable.ic_power) {
            if (BridgeState.snapshot.value.running) {
                BridgeService.stop(this)
            } else {
                if (Build.VERSION.SDK_INT >= 33 && !PhoneController.hasPerm(this, Manifest.permission.POST_NOTIFICATIONS)) {
                    permLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                }
                BridgeService.start(this)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        connCard.addView(btnStartStop)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        btnCopy = makeButton("Copy URL · Offline", blue, surface, R.drawable.ic_copy) {
            BridgeService.copyArenaSnippet(this)
        }.apply {
            isEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
        }
        val btnRotate = makeButton("New Token", sky, blue) {
            val newTok = BridgeState.rotateToken(this)
            tvToken.text = "Token: $newTok"
            Toast.makeText(this, "Token rotated", Toast.LENGTH_SHORT).show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, wrap, .67f)
        }
        btnRow.addView(btnCopy)
        btnRow.addView(btnRotate)
        connCard.addView(btnRow)

        bridge.addView(connCard)
        val companionCard = makeCard()
        companionCard.addView(heading("Floating companion", R.drawable.ic_mahiru))
        // ---- Mahiru floating companion --------------------------------------
        // Port of agent_bridge/overlay_char.py: same 7 frames, same mood logic.
        // Needs a one-time "Display over other apps" grant, which only the user
        // can give on the device.
        // `lateinit var` because the click listener has to flip its own label,
        // and a `val` cannot be referenced inside its own initialiser.
        lateinit var btnMahiru: Button
        btnMahiru = makeButton(
            if (MahiruOverlayService.isRunning) "Stop Mahiru" else "Show Mahiru",
            berry, surface
        ) {
            if (!OverlayPermission.has(this)) {
                OverlayPermission.request(this)
                OverlayPermission.oemHint()?.let {
                    Toast.makeText(this, it, Toast.LENGTH_LONG).show()
                }
            } else if (MahiruOverlayService.isRunning) {
                MahiruOverlayService.stop(this)
                btnMahiru.text = "Show Mahiru"
            } else {
                MahiruOverlayService.start(this)
                btnMahiru.text = "Stop Mahiru"
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        connCard.addView(makeButton("Stop all services", rose, berry, R.drawable.ic_power) {
            android.app.AlertDialog.Builder(this)
                .setTitle("Stop all services?")
                .setMessage("Disconnect the bridge and tunnel, stop Mahiru, voice, chat, fast capture and automation, and suspend background monitoring until you start the bridge again. Android permissions and saved chats stay intact.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Stop all") { _, _ ->
                    BridgeService.stopAll(this)
                    btnMahiru.text = "Show Mahiru"
                    Toast.makeText(this, "Services stopped", Toast.LENGTH_SHORT).show()
                }.show()
        })
        companionCard.addView(btnMahiru)
        companionCard.addView(makeButton("Open live chat", sky, blue) {
            if (OverlayPermission.has(this)) {
                MahiruOverlayService.start(this, chat = true)
                btnMahiru.text = "Stop Mahiru"
            } else OverlayPermission.request(this)
        })
        companionCard.addView(TextView(this).apply {
            text = "Tap the center of Mahiru’s bar to chat. Drag ↔ to resize or tap it to cycle sizes. Tap − to minimize, then tap the avatar to restore."
            setTextColor(ink)
            textSize = 13f
            setPadding(0, dp(12), 0, dp(8))
        })
        companionCard.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            listOf("Small" to 0.32f, "Medium" to 0.48f, "Large" to 0.68f).forEach { (name, size) ->
                addView(makeButton(name, sky, blue) {
                    if (OverlayPermission.has(this@MainActivity)) {
                        MahiruOverlayService.start(this@MainActivity, size = size)
                        btnMahiru.text = "Stop Mahiru"
                    } else OverlayPermission.request(this@MainActivity)
                }.apply {
                    setPadding(0, dp(8), 0, dp(8))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(4)
                    }
                })
            }
        })
        companionPage.addView(companionCard)
        val voice = getSharedPreferences("mahiru_voice", MODE_PRIVATE)
        val voiceCard = makeCard()
        voiceCard.addView(TextView(this).apply {
            text = "Offline voice"
            textSize = 17f
            setTextColor(ink)
            typeface = Typeface.DEFAULT_BOLD
        })
        voiceCard.addView(RadioGroup(this).apply {
            for ((key, title) in listOf("en" to "English", "ja" to "Japanese", "off" to "Mute voice")) {
                addView(RadioButton(this@MainActivity).apply {
                    id = View.generateViewId()
                    minimumHeight = dp(48)
                    text = title
                    setTextColor(ink)
                    isChecked = voice.getString("language", "en") == key
                    setOnClickListener { voice.edit().putString("language", key).apply() }
                })
            }
        })
        val volumeLabel = label("", 14f, ink, true).apply { setPadding(0, dp(12), 0, 0) }
        voiceCard.addView(volumeLabel)
        voiceCard.addView(android.widget.SeekBar(this).apply {
            max = 100
            progress = voice.getInt("volume", 65)
            volumeLabel.text = "Voice volume · $progress%"
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: android.widget.SeekBar) {}
                override fun onStopTrackingTouch(bar: android.widget.SeekBar) {}
                override fun onProgressChanged(bar: android.widget.SeekBar, value: Int, user: Boolean) {
                    volumeLabel.text = "Voice volume · $value%"
                    voice.edit().putInt("volume", value).apply()
                }
            })
        })
        fun reactionSwitch(key: String, caption: String) = Switch(this).apply {
            text = caption
            setTextColor(ink)
            minimumHeight = dp(48)
            isChecked = voice.getBoolean(key, true)
            setOnCheckedChangeListener { _, on -> voice.edit().putBoolean(key, on).apply() }
        }
        voiceCard.addView(reactionSwitch("bubbles", "English speech bubbles"))
        val cues = com.cid0980.connectwin.overlay.MahiruSpeech.Cue.values()
        val reactions = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            for (cue in cues) addView(reactionSwitch(cue.name, cue.title))
        }
        voiceCard.addView(makeButton("Choose automatic reactions", sky, blue) {
            reactions.visibility = if (reactions.visibility == View.GONE) View.VISIBLE else View.GONE
        })
        voiceCard.addView(reactions)
        val picker = android.widget.Spinner(this).apply {
            adapter = object : android.widget.ArrayAdapter<String>(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                cues.mapIndexed { index, cue -> "${index + 1} · ${cue.title}" }) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                    label(getItem(position).orEmpty(), 15f, ink, true).apply {
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = dp(42)
                        setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, android.R.drawable.arrow_down_float, 0)
                        compoundDrawableTintList = ColorStateList.valueOf(blue)
                    }
            }
            minimumHeight = dp(48)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = rounded(paper, 14, border)
            layoutParams = LinearLayout.LayoutParams(fill, wrap).apply { topMargin = dp(12) }
        }
        voiceCard.addView(TextView(this).apply {
            text = "Mute with bubbles on for text only. Silent mode and Do Not Disturb silence the voice. Call pausing stays on even if reactions are disabled."
            setTextColor(ink)
            textSize = 13f
        })
        companionPage.addView(voiceCard)

        // Only attached to the Mahiru page, not the Bridge dashboard.
        val previewCard = makeCard()
        previewCard.addView(heading("Reaction previews", R.drawable.ic_play))
        val progress = label("", 14f, berry, true).apply {
            visibility = View.GONE
            setPadding(0, dp(4), 0, dp(8))
        }
        previewCard.addView(progress)
        val allLabel = "Test all ${cues.size} reactions"
        val playAll = makeButton(allLabel, berry, surface) {
            when {
                MahiruOverlayService.previewProgress.value != null -> MahiruOverlayService.stopPreview()
                !OverlayPermission.has(this) -> OverlayPermission.request(this)
                else -> {
                    MahiruOverlayService.preview(this)
                    btnMahiru.text = "Stop Mahiru"
                }
            }
        }
        previewCard.addView(playAll)
        previewCard.addView(picker)
        val selected = makeButton("Preview selected reaction", rose, berry, R.drawable.ic_play) {
            if (OverlayPermission.has(this)) {
                MahiruOverlayService.preview(this, cues[picker.selectedItemPosition.coerceAtLeast(0)])
                btnMahiru.text = "Stop Mahiru"
            } else OverlayPermission.request(this)
        }
        previewCard.addView(selected)
        companionPage.addView(previewCard)
        lifecycleScope.launch {
            MahiruOverlayService.previewProgress.collectLatest { session ->
                val running = session != null
                progress.text = session?.let { "${it.index + 1}/${it.items.size} · ${it.cue.title}" }.orEmpty()
                progress.visibility = if (running) View.VISIBLE else View.GONE
                playAll.text = if (running) "Stop preview" else allLabel
                selected.isEnabled = !running
                selected.alpha = if (running) .5f else 1f
                picker.isEnabled = !running
            }
        }

        // Local, best-effort monitor; no conversation content is saved or transmitted.
        val arenaCard = makeCard()
        arenaCard.addView(TextView(this).apply {
            text = "Arena completion notification"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ink)
        })
        arenaCard.addView(Switch(this).apply {
            minimumHeight = dp(48)
            text = "Notify when Arena finishes"
            setTextColor(ink)
            isChecked = ArenaCompletionMonitor.enabled(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                ArenaCompletionMonitor.setEnabled(this@MainActivity, checked)
                if (checked && Build.VERSION.SDK_INT >= 33 && !PhoneController.hasPerm(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS)) {
                    permLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                }
            }
        })
        arenaCard.addView(TextView(this).apply {
            text = "Your agent can send a completion notification directly via the authenticated bridge, even when Arena is not visible. Automatic on-screen detection is best effort and requires the Arena agent page visible in Chrome and accessibility enabled. It reads only the page address and composer controls locally, and may miss or misidentify transitions. Notifications must be enabled; sound follows Android volume, channel and Do Not Disturb settings."
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(8), 0, dp(8))
        })
        arenaCard.addView(makeButton("Test notification sound", sky, blue) {
            if (Build.VERSION.SDK_INT >= 33 && !PhoneController.hasPerm(this, Manifest.permission.POST_NOTIFICATIONS)) {
                permLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                Toast.makeText(this, "Allow notifications, then tap Test again.", Toast.LENGTH_LONG).show()
            } else {
                val sent = ArenaCompletionMonitor.notify(this, test = true)
                Toast.makeText(this, if (sent) "Test sent. Check notification sound settings if silent." else "Enable Connect-win notifications in Android settings.", Toast.LENGTH_LONG).show()
            }
        })
        settings.addView(arenaCard)

        // Realtime fast-capture card (MediaProjection) for games / low-latency control.
        val captureCard = makeCard()
        captureCard.addView(TextView(this).apply {
            text = "Realtime fast capture"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ink)
        })
        captureCard.addView(TextView(this).apply {
            text = "One-time screen-share consent unlocks a high-frame-rate feed (no 3 fps screenshot limit). Required for smooth game vision, live streaming and on-device reflexes. A persistent notification shows while capture is active."
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(6), 0, dp(10))
        })
        captureCard.addView(makeButton("Enable fast capture", blue, surface) {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as android.media.projection.MediaProjectionManager
            captureLauncher.launch(mpm.createScreenCaptureIntent())
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        })
        captureCard.addView(makeButton("Stop fast capture", sky, blue) {
            com.cid0980.connectwin.realtime.ScreenCaptureService.stop(this)
            Toast.makeText(this, "Fast capture stopped", Toast.LENGTH_SHORT).show()
        })
        settings.addView(captureCard)

        // 2. Android 13-16 Restricted Settings Helper Card
        if (Build.VERSION.SDK_INT >= 33) {
            val restrictCard = makeCard()
            restrictCard.addView(TextView(this).apply {
                text = "Restricted settings · Android 13–16"
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(berry)
            })
            restrictCard.addView(TextView(this).apply {
                text = "If Accessibility or Notification toggle says 'Restricted setting', tap below -> tap ⋮ (top-right menu) -> 'Allow restricted settings'."
                textSize = 12.5f
                setTextColor(ink)
                setPadding(0, dp(4), 0, dp(10))
            })
            restrictCard.addView(makeButton("Open Connect-win App Info", rose, berry) {
                val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", packageName, null)
                }
                startActivity(i)
            })
            access.addView(restrictCard)
        }

        // 3. Interactive Permissions Checklist Card
        val permCard = makeCard()
        val permHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        permHeader.addView(TextView(this).apply {
            text = "Permissions"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ink)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        permCard.addView(permHeader)
        permCard.addView(makeButton("Grant Runtime All", sky, blue) {
            requestAllRuntimePerms()
        })

        permsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        permCard.addView(permsContainer)
        access.addView(permCard)

        // 4. Tunnel & Startup Settings Card
        val cfgCard = makeCard()
        cfgCard.addView(TextView(this).apply {
            text = "Tunnel & startup"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ink)
            setPadding(0, 0, 0, dp(8))
        })

        val swBoot = Switch(this).apply {
            minimumHeight = dp(48)
            text = "Auto-start Bridge on Phone Boot"
            setTextColor(ink)
            isChecked = BridgeState.isAutoBoot(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                BridgeState.setAutoBoot(this@MainActivity, checked)
            }
            setPadding(0, dp(4), 0, dp(10))
        }
        cfgCard.addView(swBoot)

        cfgCard.addView(TextView(this).apply {
            text = "Named Cloudflare Tunnel Token (leave empty for free Quick Tunnel):"
            textSize = 12f
            setTextColor(muted)
        })
        etNamedToken = EditText(this).apply {
            hint = "eyJhIjoi... (optional permanent tunnel token)"
            setHintTextColor(muted)
            setTextColor(ink)
            textSize = 13f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setText(BridgeState.getNamedTunnelToken(this@MainActivity))
        }
        cfgCard.addView(etNamedToken)

        etCustomHost = EditText(this).apply {
            hint = "https://mobile.yourdomain.com (optional display URL)"
            setHintTextColor(muted)
            setTextColor(ink)
            textSize = 13f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(BridgeState.getCustomHostname(this@MainActivity))
        }
        cfgCard.addView(etCustomHost)

        cfgCard.addView(TextView(this).apply {
            text = "Tunnel protocol (Auto = QUIC, falls back to HTTP/2 if your network blocks it):"
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(10), 0, 0)
        })
        val protoLabels = mapOf("auto" to "Auto", "quic" to "QUIC", "http2" to "HTTP/2")
        val currentProto = BridgeState.getTunnelProtocol(this)
        val rgProto = RadioGroup(this).apply { orientation = if (resources.configuration.screenWidthDp < 375 || resources.configuration.fontScale > 1.15f) RadioGroup.VERTICAL else RadioGroup.HORIZONTAL }
        val protoIds = mutableMapOf<Int, String>()
        BridgeState.TUNNEL_PROTOCOLS.forEach { proto ->
            val rb = RadioButton(this).apply {
                id = View.generateViewId()
                text = protoLabels[proto] ?: proto
                setTextColor(ink)
                minimumHeight = dp(48)
                setPadding(0, 0, dp(8), 0)
            }
            protoIds[rb.id] = proto
            rgProto.addView(rb)
            if (proto == currentProto) rgProto.check(rb.id)
        }
        cfgCard.addView(rgProto)

        cfgCard.addView(makeButton("Save Tunnel Config & Reconnect", sky, blue) {
            BridgeState.setNamedTunnelToken(this, etNamedToken.text.toString())
            BridgeState.setCustomHostname(this, etCustomHost.text.toString())
            protoIds[rgProto.checkedRadioButtonId]?.let { BridgeState.setTunnelProtocol(this, it) }
            if (BridgeState.snapshot.value.running) {
                startService(Intent(this, BridgeService::class.java).setAction(BridgeService.ACTION_RESTART_TUNNEL))
            }
            Toast.makeText(this, "Tunnel settings saved", Toast.LENGTH_SHORT).show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        })
        settings.addView(cfgCard)

        val developer = makeCard()
        developer.addView(heading("Developer", R.drawable.ic_access))
        developer.addView(label("Cid  ·  @cid0980", 18f, ink, true))
        developer.addView(label("Connect-win  ·  v${BridgeState.VERSION}", 14f, muted).apply {
            setPadding(0, dp(4), 0, dp(6))
        })
        val repository = "https://github.com/cid0980/Connect-win"
        val revision = BuildConfig.GIT_REVISION
        val branch = BuildConfig.GIT_REF.ifBlank { "Local build" }
        developer.addView(label("Repository  ·  cid0980/Connect-win", 14f, ink))
        developer.addView(label("Git ref  ·  $branch", 14f, muted))
        if (revision.isNotBlank()) {
            developer.addView(label("Commit  ·  ${revision.take(8)}", 14f, muted).apply {
                typeface = Typeface.MONOSPACE
                setTextIsSelectable(true)
            })
        }
        fun developerLink(title: String, url: String) {
            developer.addView(makeButton(title) {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                } catch (_: android.content.ActivityNotFoundException) {
                    Toast.makeText(this, "No browser available", Toast.LENGTH_SHORT).show()
                }
            })
        }
        developerLink("GitHub profile", "https://github.com/cid0980")
        developerLink("Project source", repository)
        if (revision.isNotBlank()) developerLink("View build commit", "$repository/commit/$revision")
        settings.addView(developer)

        // 5. Live Audit Log Card
        val auditCard = makeCard()
        auditCard.addView(heading("Live audit log", R.drawable.ic_log))
        tvAudit = TextView(this).apply {
            text = "No activity yet."
            setLineSpacing(dp(4).toFloat(), 1f)
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            setTextColor(muted)
        }
        auditCard.addView(tvAudit)
        bridge.addView(auditCard)

        return shell(listOf(bridge, companionPage, access, settings))
    }

    private fun observeState() {
        lifecycleScope.launch {
            BridgeState.snapshot.collectLatest { snap ->
                val connected = snap.running && snap.tunnelStatus.startsWith("Connected")
                val ready = snap.copyUrl() != null
                val title = snap.copyButtonTitle()
                if (btnCopy.tag != title) {
                    btnCopy.tag = title
                    btnCopy.text = title
                    btnCopy.isEnabled = ready
                    styleButton(btnCopy, if (ready) blue else sky, if (ready) surface else muted)
                }
                val badge = if (connected) "LIVE" else if (snap.running) "STARTING" else "STOPPED"
                if (tvStatusBadge.tag != badge) {
                    tvStatusBadge.tag = badge
                    tvStatusBadge.text = badge
                    tvStatusBadge.background = rounded(if (connected) mint else if (snap.running) rose else surface, 18)
                    tvStatusBadge.setTextColor(if (connected) pine else if (snap.running) berry else muted)
                    heroStatus.text = if (connected) "Connected" else if (snap.running) "Starting" else "Offline"
                    btnStartStop.text = if (snap.running) "Stop Bridge" else "Start Bridge & Tunnel"
                    if (snap.running) styleButton(btnStartStop, rose, berry) else styleButton(btnStartStop, blue, surface)
                }
                heroCount.text = "${snap.requestCount} " + if (snap.requestCount.toLong() == 1L) "request" else "requests"
                tvTunnelUrl.text = if (snap.running) "URL: ${snap.tunnelUrl ?: snap.tunnelStatus}" else "Tunnel URL: Stopped"
                tvToken.text = "Token: ${BridgeState.getOrCreateToken(this@MainActivity)}"
                tvStats.text = "Status: ${snap.tunnelStatus}"
            }
        }

        lifecycleScope.launch {
            BridgeState.auditLines.collectLatest { lines ->
                tvAudit.text = if (lines.isEmpty()) "No activity yet."
                else lines.takeLast(25).reversed().joinToString("\n")
            }
        }
    }

    @SuppressLint("BatteryLife")
    private fun refreshPermissionsUi() {
        permsContainer.removeAllViews()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager

        data class PermRow(val title: String, val sub: String, val granted: Boolean, val act: () -> Unit)

        val rows = listOf(
            PermRow(
                "1. Accessibility Service (Required)",
                "Touch gestures, UI DOM tree, zero-popup screenshots",
                PhoneController.isAccessibilityEnabled(this)
            ) { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },

            PermRow(
                "2. Notification Access",
                "Read alerts/OTPs, inline WhatsApp/SMS replies, dismiss",
                PhoneController.isNotificationListenerEnabled(this)
            ) { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) },

            PermRow(
                "3. All Files Access (/sdcard)",
                "Upload, download, list & edit phone storage",
                Environment.isExternalStorageManager()
            ) {
                val i = Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                runCatching { startActivity(i) }.onFailure {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            },

            PermRow(
                "4. Unrestricted Battery",
                "Prevents Android from sleeping tunnel when locked",
                pm.isIgnoringBatteryOptimizations(packageName)
            ) {
                val i = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
                startActivity(i)
            },

            PermRow(
                "5. Display Over Other Apps",
                "Allows launching apps reliably from background",
                Settings.canDrawOverlays(this)
            ) {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                )
            },

            PermRow(
                "6. Modify System Settings",
                "Screen brightness & system toggles",
                Settings.System.canWrite(this)
            ) {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName"))
                )
            },

            PermRow(
                "7. Install Unknown Apps",
                "Trigger APK installations & self-updates",
                packageManager.canRequestPackageInstalls()
            ) {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
                )
            },

            PermRow(
                "8. Location, Camera, SMS, Contacts & Phone",
                "GPS, headless Camera2 photo, OTP/SMS, calls & mic",
                PhoneController.hasPerm(this, Manifest.permission.ACCESS_FINE_LOCATION) &&
                    PhoneController.hasPerm(this, Manifest.permission.CAMERA) &&
                    PhoneController.hasPerm(this, Manifest.permission.READ_SMS) &&
                    PhoneController.hasPerm(this, Manifest.permission.READ_CONTACTS)
            ) { requestAllRuntimePerms() }
        )

        for (r in rows) {
            val rowView = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, dp(8))
            }
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = dp(8)
                }
            }
            textCol.addView(TextView(this).apply {
                text = r.title
                textSize = 13.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ink)
            })
            textCol.addView(TextView(this).apply {
                text = r.sub
                textSize = 12.5f
                setTextColor(muted)
            })

            val badge = makeButton(
                if (r.granted) "READY" else "GRANT",
                if (r.granted) mint else sky,
                if (r.granted) pine else blue
            ) { r.act() }.apply { layoutParams = LinearLayout.LayoutParams(wrap, wrap) }

            rowView.addView(textCol)
            rowView.addView(badge)
            permsContainer.addView(rowView)
        }
    }

    private fun requestAllRuntimePerms() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_SMS,
            Manifest.permission.SEND_SMS,
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.WRITE_CONTACTS,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_PHONE_STATE
        )
        if (Build.VERSION.SDK_INT >= 33) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permLauncher.launch(perms.toTypedArray())
    }
}
