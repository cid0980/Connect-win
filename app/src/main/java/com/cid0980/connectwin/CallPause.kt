package com.cid0980.connectwin

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.telephony.TelephonyManager
import com.cid0980.connectwin.overlay.CompanionSignals
import com.cid0980.connectwin.realtime.ReflexEngine

/** Lives with the bridge, not the avatar. No call log, caller identity or audio capture. */
object CallPause {
    @Volatile var active = false
        private set
    @Volatile var ringing = false
        private set
    @Volatile var generation = 0L
        private set
    val blocked get() = active || LiveChat.held
    val epoch get() = generation + LiveChat.generation
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private var monitor: Runnable? = null

    // Both services run on the main thread; keep monitoring until both are gone.
    private val owners = mutableSetOf<Context>()
    @Suppress("DEPRECATION")
    fun start(context: Context) {
        owners.add(context)
        if (monitor != null) return
        val ctx = context.applicationContext
        val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val phone = ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        val task = object : Runnable {
            override fun run() {
                if (monitor !== this) return
                val state = if (ctx.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED)
                    runCatching { phone?.callState }.getOrNull() else null
                val mode = audio.mode
                val talking = state == TelephonyManager.CALL_STATE_OFFHOOK || mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION
                ringing = !talking && (state == TelephonyManager.CALL_STATE_RINGING || mode == AudioManager.MODE_RINGTONE)
                val paused = ringing || talking
                if (paused && !active) {
                    active = true
                    generation++
                    CompanionSignals.gate.stop()
                    ReflexEngine.releaseAllPointers()
                    BridgeState.log("Automation paused for call")
                } else if (!paused && active) {
                    active = false
                    BridgeState.log("Call ended; ready for new requests")
                }
                handler.postDelayed(this, 400L)
            }
        }
        monitor = task
        task.run()
    }

    fun stop(context: Context) {
        owners.remove(context)
        if (owners.isNotEmpty()) return
        monitor?.let { handler.removeCallbacks(it) }
        monitor = null
        active = false
        ringing = false
        generation++
        CompanionSignals.gate.stop()
    }
}
