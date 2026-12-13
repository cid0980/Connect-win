package com.cid0980.connectwin

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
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

    private lateinit var tvStatusBadge: TextView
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
        setContentView(buildUi())
        observeState()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionsUi()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun cardBg(strokeColor: Int = Color.parseColor("#243044")): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14).toFloat()
            setColor(Color.parseColor("#151C28"))
            setStroke(dp(1), strokeColor)
        }

    private fun pillBg(fillColor: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(10).toFloat()
            setColor(fillColor)
        }

    private fun makeCard(strokeColor: Int = Color.parseColor("#243044")): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(strokeColor)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }

    private fun makeButton(label: String, bgHex: String, textHex: String = "#0B0F17", onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.parseColor(textHex))
            typeface = Typeface.DEFAULT_BOLD
            background = pillBg(Color.parseColor(bgHex))
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setOnClickListener { onClick() }
        }

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private fun buildUi(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0F17"))
            isFillViewport = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(32))
        }
        scroll.addView(root)

        // Header
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(16) }
        }
        // Mahiru's face next to the wordmark — same art as the launcher icon.
        val avatar = ImageView(this).apply {
            setImageResource(R.drawable.mahiru_avatar)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                rightMargin = dp(12)
            }
        }
        headerRow.addView(avatar)

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "Connect-win"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F8FAFC"))
        })
        titleCol.addView(TextView(this).apply {
            text = "Mobile Agent Bridge · v${BridgeState.VERSION}"
            textSize = 13f
            setTextColor(Color.parseColor("#94A3B8"))
        })
        tvStatusBadge = TextView(this).apply {
            text = "STOPPED"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F8FAFC"))
            background = pillBg(Color.parseColor("#334155"))
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        headerRow.addView(titleCol)
        headerRow.addView(tvStatusBadge)
        root.addView(headerRow)

        // 1. Live Connection & Control Card
        val connCard = makeCard(Color.parseColor("#06B6D4"))
        tvTunnelUrl = TextView(this).apply {
            text = "Tunnel URL: Not running"
            textSize = 14f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#38BDF8"))
            setTextIsSelectable(true)
        }
        tvToken = TextView(this).apply {
            text = "Token: ${BridgeState.getOrCreateToken(this@MainActivity)}"
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, dp(6), 0, dp(6))
            setTextIsSelectable(true)
        }
        tvStats = TextView(this).apply {
            text = "Port: 127.0.0.1:${BridgeState.HTTP_PORT} · Requests: 0"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 0, 0, dp(12))
        }
        connCard.addView(tvTunnelUrl)
        connCard.addView(tvToken)
        connCard.addView(tvStats)

        btnStartStop = makeButton("Start Bridge & Tunnel", "#10B981") {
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
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val btnCopy = makeButton("Copy URL + Token", "#06B6D4") {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Connect-win", BridgeService.buildArenaSnippet(this)))
            Toast.makeText(this, "Copied! Paste into Arena chat.", Toast.LENGTH_SHORT).show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
        }
        val btnRotate = makeButton("New Token", "#334155", "#F8FAFC") {
            val newTok = BridgeState.rotateToken(this)
            tvToken.text = "Token: $newTok"
            Toast.makeText(this, "Token rotated", Toast.LENGTH_SHORT).show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        btnRow.addView(btnCopy)
        btnRow.addView(btnRotate)
        connCard.addView(btnRow)

        // ---- Mahiru floating companion --------------------------------------
        // Port of agent_bridge/overlay_char.py: same 7 frames, same mood logic.
        // Needs a one-time "Display over other apps" grant, which only the user
        // can give on the device.
        // `lateinit var` because the click listener has to flip its own label,
        // and a `val` cannot be referenced inside its own initialiser.
        lateinit var btnMahiru: Button
        btnMahiru = makeButton(
            if (MahiruOverlayService.isRunning) "Hide Mahiru" else "Show Mahiru",
            "#8B5CF6"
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
                btnMahiru.text = "Hide Mahiru"
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        connCard.addView(btnMahiru)
        connCard.addView(makeButton("Test all 7 poses · 14s", "#C4B5FD") {
            if (OverlayPermission.has(this)) {
                MahiruOverlayService.start(this, demo = true)
                btnMahiru.text = "Hide Mahiru"
            } else OverlayPermission.request(this)
        })
        connCard.addView(TextView(this).apply {
            text = "Drag ↔ to resize or tap it to cycle sizes. Tap − to minimize, then tap the avatar to restore."
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 13f
            setPadding(0, dp(12), 0, dp(8))
        })
        connCard.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            listOf("Small" to 0.32f, "Medium" to 0.48f, "Large" to 0.68f).forEach { (name, size) ->
                addView(makeButton(name, "#334155", "#FFFFFF") {
                    if (OverlayPermission.has(this@MainActivity)) {
                        MahiruOverlayService.start(this@MainActivity, size = size)
                        btnMahiru.text = "Hide Mahiru"
                    } else OverlayPermission.request(this@MainActivity)
                }.apply {
                    setPadding(0, dp(8), 0, dp(8))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(4)
                    }
                })
            }
        })
        root.addView(connCard)
        val voice = getSharedPreferences("mahiru_voice", MODE_PRIVATE)
        val voiceCard = makeCard(Color.parseColor("#A78BFA"))
        voiceCard.addView(TextView(this).apply {
            text = "Mahiru · Offline voice"
            textSize = 17f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        })
        voiceCard.addView(RadioGroup(this).apply {
            for ((key, title) in listOf("en" to "English", "ja" to "Japanese", "off" to "Mute voice")) {
                addView(RadioButton(this@MainActivity).apply {
                    id = View.generateViewId()
                    text = title
                    setTextColor(Color.WHITE)
                    isChecked = voice.getString("language", "en") == key
                    setOnClickListener { voice.edit().putString("language", key).apply() }
                })
            }
        })
        val volumeLabel = TextView(this).apply { setTextColor(Color.WHITE) }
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
            setTextColor(Color.WHITE)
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
        voiceCard.addView(makeButton("Choose automatic reactions", "#334155", "#FFFFFF") {
            reactions.visibility = if (reactions.visibility == View.GONE) View.VISIBLE else View.GONE
        })
        voiceCard.addView(reactions)
        val picker = android.widget.Spinner(this).apply {
            adapter = android.widget.ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                cues.mapIndexed { index, cue -> "${index + 1} · ${cue.title}" })
            minimumHeight = dp(48)
            setBackgroundColor(Color.parseColor("#EDE9FE"))
        }
        voiceCard.addView(picker)
        voiceCard.addView(makeButton("Preview selected reaction", "#C4B5FD") {
            if (OverlayPermission.has(this)) {
                MahiruOverlayService.preview(this, cues[picker.selectedItemPosition.coerceAtLeast(0)])
                btnMahiru.text = "Hide Mahiru"
            } else OverlayPermission.request(this)
        })
        voiceCard.addView(TextView(this).apply {
            text = "Mute with bubbles on for text only. Silent mode and Do Not Disturb silence the voice. Call pausing stays on even if reactions are disabled."
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 13f
        })
        root.addView(voiceCard)

        // Local, best-effort monitor; no conversation content is saved or transmitted.
        val arenaCard = makeCard(Color.parseColor("#A78BFA"))
        arenaCard.addView(TextView(this).apply {
            text = "Arena completion notification"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F8FAFC"))
        })
        arenaCard.addView(Switch(this).apply {
            text = "Notify when Arena finishes"
            setTextColor(Color.parseColor("#CBD5E1"))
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
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(8), 0, dp(8))
        })
        arenaCard.addView(makeButton("Test notification sound", "#334155", "#F8FAFC") {
            if (Build.VERSION.SDK_INT >= 33 && !PhoneController.hasPerm(this, Manifest.permission.POST_NOTIFICATIONS)) {
                permLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                Toast.makeText(this, "Allow notifications, then tap Test again.", Toast.LENGTH_LONG).show()
            } else {
                val sent = ArenaCompletionMonitor.notify(this, test = true)
                Toast.makeText(this, if (sent) "Test sent. Check notification sound settings if silent." else "Enable Connect-win notifications in Android settings.", Toast.LENGTH_LONG).show()
            }
        })
        root.addView(arenaCard)

        // Realtime fast-capture card (MediaProjection) for games / low-latency control.
        val captureCard = makeCard(Color.parseColor("#22D3EE"))
        captureCard.addView(TextView(this).apply {
            text = "Realtime fast capture"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F8FAFC"))
        })
        captureCard.addView(TextView(this).apply {
            text = "One-time screen-share consent unlocks a high-frame-rate feed (no 3 fps screenshot limit). Required for smooth game vision, live streaming and on-device reflexes. A persistent notification shows while capture is active."
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(6), 0, dp(10))
        })
        captureCard.addView(makeButton("Enable fast capture", "#22D3EE") {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as android.media.projection.MediaProjectionManager
            captureLauncher.launch(mpm.createScreenCaptureIntent())
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        })
        captureCard.addView(makeButton("Stop fast capture", "#334155", "#F8FAFC") {
            com.cid0980.connectwin.realtime.ScreenCaptureService.stop(this)
            Toast.makeText(this, "Fast capture stopped", Toast.LENGTH_SHORT).show()
        })
        root.addView(captureCard)

        // 2. Android 13-16 Restricted Settings Helper Card
        if (Build.VERSION.SDK_INT >= 33) {
            val restrictCard = makeCard(Color.parseColor("#F59E0B"))
            restrictCard.addView(TextView(this).apply {
                text = "Android 13–16 Sideload Unlock (One-Time)"
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#FBBF24"))
            })
            restrictCard.addView(TextView(this).apply {
                text = "If Accessibility or Notification toggle says 'Restricted setting', tap below -> tap ⋮ (top-right menu) -> 'Allow restricted settings'."
                textSize = 12.5f
                setTextColor(Color.parseColor("#CBD5E1"))
                setPadding(0, dp(4), 0, dp(10))
            })
            restrictCard.addView(makeButton("Open Connect-win App Info", "#F59E0B") {
                val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", packageName, null)
                }
                startActivity(i)
            })
            root.addView(restrictCard)
        }

        // 3. Interactive Permissions Checklist Card
        val permCard = makeCard()
        val permHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        permHeader.addView(TextView(this).apply {
            text = "Permissions Control Center"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F8FAFC"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        permHeader.addView(makeButton("Grant Runtime All", "#1E293B", "#38BDF8") {
            requestAllRuntimePerms()
        })
        permCard.addView(permHeader)

        permsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        permCard.addView(permsContainer)
        root.addView(permCard)

        // 4. Tunnel & Startup Settings Card
        val cfgCard = makeCard()
        cfgCard.addView(TextView(this).apply {
            text = "Tunnel & Boot Options"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F8FAFC"))
            setPadding(0, 0, 0, dp(8))
        })

        val swBoot = Switch(this).apply {
            text = "Auto-start Bridge on Phone Boot"
            setTextColor(Color.parseColor("#CBD5E1"))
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
            setTextColor(Color.parseColor("#94A3B8"))
        })
        etNamedToken = EditText(this).apply {
            hint = "eyJhIjoi... (optional permanent tunnel token)"
            setHintTextColor(Color.parseColor("#475569"))
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 13f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setText(BridgeState.getNamedTunnelToken(this@MainActivity))
        }
        cfgCard.addView(etNamedToken)

        etCustomHost = EditText(this).apply {
            hint = "https://mobile.yourdomain.com (optional display URL)"
            setHintTextColor(Color.parseColor("#475569"))
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 13f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(BridgeState.getCustomHostname(this@MainActivity))
        }
        cfgCard.addView(etCustomHost)

        cfgCard.addView(TextView(this).apply {
            text = "Tunnel protocol (Auto = QUIC, falls back to HTTP/2 if your network blocks it):"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(10), 0, 0)
        })
        val protoLabels = mapOf("auto" to "Auto", "quic" to "QUIC", "http2" to "HTTP/2")
        val currentProto = BridgeState.getTunnelProtocol(this)
        val rgProto = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val protoIds = mutableMapOf<Int, String>()
        BridgeState.TUNNEL_PROTOCOLS.forEach { proto ->
            val rb = RadioButton(this).apply {
                id = View.generateViewId()
                text = protoLabels[proto] ?: proto
                setTextColor(Color.parseColor("#CBD5E1"))
                setPadding(0, 0, dp(12), 0)
            }
            protoIds[rb.id] = proto
            rgProto.addView(rb)
            if (proto == currentProto) rgProto.check(rb.id)
        }
        cfgCard.addView(rgProto)

        cfgCard.addView(makeButton("Save Tunnel Config & Reconnect", "#334155", "#F8FAFC") {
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
        root.addView(cfgCard)

        // 5. Live Audit Log Card
        val auditCard = makeCard()
        auditCard.addView(TextView(this).apply {
            text = "Live Audit Log"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F8FAFC"))
            setPadding(0, 0, 0, dp(6))
        })
        tvAudit = TextView(this).apply {
            text = "No activity yet."
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#94A3B8"))
        }
        auditCard.addView(tvAudit)
        root.addView(auditCard)

        return scroll
    }

    private fun observeState() {
        lifecycleScope.launch {
            BridgeState.snapshot.collectLatest { snap ->
                if (snap.running) {
                    val connected = snap.tunnelUrl != null || snap.tunnelStatus.startsWith("Connected")
                    tvStatusBadge.text = if (connected) "LIVE" else "STARTING"
                    tvStatusBadge.background = pillBg(
                        Color.parseColor(if (connected) "#10B981" else "#F59E0B")
                    )
                    tvTunnelUrl.text = "URL: ${snap.tunnelUrl ?: snap.tunnelStatus}"
                    btnStartStop.text = "Stop Bridge"
                    btnStartStop.background = pillBg(Color.parseColor("#EF4444"))
                    btnStartStop.setTextColor(Color.WHITE)
                } else {
                    tvStatusBadge.text = "STOPPED"
                    tvStatusBadge.background = pillBg(Color.parseColor("#334155"))
                    tvTunnelUrl.text = "Tunnel URL: Stopped"
                    btnStartStop.text = "Start Bridge & Tunnel"
                    btnStartStop.background = pillBg(Color.parseColor("#10B981"))
                    btnStartStop.setTextColor(Color.parseColor("#0B0F17"))
                }
                tvToken.text = "Token: ${BridgeState.getOrCreateToken(this@MainActivity)}"
                tvStats.text = "Local: 127.0.0.1:${BridgeState.HTTP_PORT} · Status: ${snap.tunnelStatus} · Requests: ${snap.requestCount}"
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
                setTextColor(Color.parseColor("#F8FAFC"))
            })
            textCol.addView(TextView(this).apply {
                text = r.sub
                textSize = 11.5f
                setTextColor(Color.parseColor("#94A3B8"))
            })

            val badge = makeButton(
                if (r.granted) "READY" else "GRANT",
                if (r.granted) "#064E3B" else "#06B6D4",
                if (r.granted) "#34D399" else "#0B0F17"
            ) { r.act() }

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
