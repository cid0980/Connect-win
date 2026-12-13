package com.cid0980.connectwin.overlay

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import com.cid0980.connectwin.CallPause
import com.cid0980.connectwin.R

/** All calls on the main thread. Voice is local and never raises system volume. */
class MahiruSpeech(private val context: Context) {
    enum class Cue(val title: String, val text: String, val art: Int, val x: Int, val y: Int,
                   val handX: Int, val handY: Int, val en: Int, val ja: Int) {
        START("Starting", "Leave it to me, Cid. I’ll take care of everything.",
            R.drawable.cue_01, 925, 370, 700, 491, R.raw.en_01_start, R.raw.ja_01_start),
        WAIT("Please wait", "Um… could you let me use your phone for a little while? I’m still working.",
            R.drawable.cue_02, 924, 376, 701, 520, R.raw.en_02_wait, R.raw.ja_02_wait),
        REPEAT("Interrupted", "Cid… you’re making this a little difficult for me, you know?",
            R.drawable.cue_03, 921, 370, 861, 661, R.raw.en_03_repeated, R.raw.ja_03_repeated),
        TAP("Tapped", "Hmm? Is there something you need?",
            R.drawable.cue_04, 921, 376, 807, 477, R.raw.en_04_tap, R.raw.ja_04_tap),
        DONE("Finished", "All done! You can use your phone again. Thank you for waiting.",
            R.drawable.cue_05, 926, 371, 730, 510, R.raw.en_05_complete, R.raw.ja_05_complete),
        CALL("Incoming call", "Oh, someone’s calling you. I’ll pause my work for now.",
            R.drawable.cue_06, 919, 377, 743, 495, R.raw.en_06_incoming, R.raw.ja_06_incoming),
        BACK("Call ended", "Welcome back. Shall I continue where I left off?",
            R.drawable.cue_07, 927, 372, 578, 756, R.raw.en_07_after_call, R.raw.ja_07_after_call),
        ERROR("Failure", "Oh dear… that didn’t go as planned. Let me try again.",
            R.drawable.cue_08, 927, 372, 764, 365, R.raw.en_08_failure, R.raw.ja_08_failure),
        BATTERY("Low battery", "Cid, your battery is getting low. Could you plug in the charger?",
            R.drawable.cue_09, 925, 375, 709, 487, R.raw.en_09_battery, R.raw.ja_09_battery),
        SLEEP("Sleepy", "Mmm… wake me up if you need anything, okay?",
            R.drawable.cue_10, 928, 377, 746, 480, R.raw.en_10_sleepy, R.raw.ja_10_sleepy),
        WELCOME("Welcome back", "You’re back! I was starting to feel a little lonely.",
            R.drawable.cue_11, 928, 369, 1103, 137, R.raw.en_11_welcome, R.raw.ja_11_welcome),
        MINI("Minimize", "I’ll stay out of your way for now.",
            R.drawable.cue_12, 928, 375, 719, 492, R.raw.en_12_minimize, R.raw.ja_12_minimize),
        RESTORE("Restore", "There you are. Did you miss me?",
            R.drawable.cue_13, 929, 371, 730, 474, R.raw.en_13_restore, R.raw.ja_13_restore)
    }
    data class Line(val bubble: String, val en: Int, val ja: Int)
    private val clips = mapOf(
        Cue.WAIT to listOf(
            Line("Cid, could you give me a moment? I’m using the screen.", R.raw.en_wait_a, R.raw.ja_wait_a),
            Line("Just a moment, Cid. Could I finish this first?", R.raw.en_wait_b, R.raw.ja_wait_b)),
        Cue.DONE to listOf(
            Line("All done, Cid! Your phone’s all yours again.", R.raw.en_done_a, R.raw.ja_done_a),
            Line("I’m finished! Thanks for waiting, Cid.", R.raw.en_done_b, R.raw.ja_done_b)),
        Cue.CALL to listOf(Line("You have a call! I’ve paused for you.", R.raw.en_call, R.raw.ja_call))
    )
    private val previous = mutableMapOf<Cue, Line>()
    private var player: MediaPlayer? = null
    private val prefs = context.getSharedPreferences("mahiru_voice", Context.MODE_PRIVATE)
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val notifications = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private var current: Cue? = null
    private var language = "en"
    private var level = 0f
    private fun audible(cue: Cue): Boolean {
        if (prefs.getString("language", "en") == "off" || prefs.getInt("volume", 65) == 0) return false
        if (audio.ringerMode != AudioManager.RINGER_MODE_NORMAL ||
            notifications.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL) return false
        if (audio.mode == AudioManager.MODE_IN_CALL || audio.mode == AudioManager.MODE_IN_COMMUNICATION) return false
        return !CallPause.active || (cue == Cue.CALL && CallPause.ringing)
    }
    fun stop() {
        ready = false
        player?.release()
        player = null
        current = null
    }
    fun sync() {
        val cue = current ?: return
        if (!audible(cue) || prefs.getString("language", "en") != language) { stop(); return }
        val value = prefs.getInt("volume", 65) / 100f
        if (ready && level != value) { level = value; player?.setVolume(value, value) }
    }
    private var levels = ""
    private var ready = false
    fun playing() = ready && player?.isPlaying == true
    fun mouth(): Int {
        val p = player ?: return 0
        return if (ready && p.isPlaying) levels.getOrNull(p.currentPosition / 60)?.digitToInt() ?: 0 else 0
    }
    fun play(cue: Cue, preview: Boolean): String {
        stop()
        val choices = listOf(Line(cue.text, cue.en, cue.ja)) + clips[cue].orEmpty()
        val line = if (preview || previous[cue] == null) choices.first() else choices.filterNot { it == previous[cue] }.randomOrNull() ?: choices.first()
        previous[cue] = line
        if (!audible(cue)) return line.bubble
        language = prefs.getString("language", "en") ?: "en"
        level = prefs.getInt("volume", 65) / 100f
        current = cue
        runCatching {
            val p = MediaPlayer()
            player = p
            p.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            val raw = if (language == "ja") line.ja else line.en
            levels = MouthTrack.levels(raw)
            context.resources.openRawResourceFd(raw).use {
                p.setDataSource(it.fileDescriptor, it.startOffset, it.length)
            }
            p.setOnPreparedListener {
                if (player === it && audible(cue)) { it.setVolume(level, level); it.start(); ready = true }
                else if (player === it) stop()
            }
            p.setOnCompletionListener { if (player === it) stop() }
            p.setOnErrorListener { mp, _, _ -> if (player === mp) stop(); true }
            p.prepareAsync()
        }.onFailure { stop() }
        return line.bubble
    }
}
