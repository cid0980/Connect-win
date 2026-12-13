package com.cid0980.connectwin

import android.content.Context
import android.content.SharedPreferences
import com.cid0980.connectwin.overlay.CompanionSignals
import com.cid0980.connectwin.realtime.ReflexEngine
import org.json.JSONArray
import org.json.JSONObject

internal object LiveChat {
    private lateinit var storage: SharedPreferences
    private var box = ChatInbox()
    @Volatile var held = false; private set
    @Volatile var generation = 0L; private set
    @Volatile var revision = 0L; private set
    @Volatile var replies = 0; private set
    @Volatile var pending = 0; private set
    // Drafts stay in memory across both views and configuration changes.
    @Volatile var draft = ""
    @Volatile var fullScreen = false
    @Volatile var panelOpen = false
    @Volatile var lastReplyAt = -10000L; private set
    @Volatile var lastAckAt = -10000L; private set
    @Synchronized fun init(ctx: Context) {
        if (::storage.isInitialized) return
        storage = ctx.applicationContext.getSharedPreferences("live_chat_v1", Context.MODE_PRIVATE)
        box = ChatInbox(storage.getLong("next",1L), storage.getString("state","running") ?: "running")
        runCatching {
            val items = JSONArray(storage.getString("messages","[]") ?: "[]")
            for (i in 0 until items.length()) {
                val j=items.getJSONObject(i)
                box.rows.add(ChatInbox.Entry(j.getLong("id"),j.getString("text"),j.getString("from")=="agent",
                    j.getBoolean("urgent"),j.getLong("time_ms"),j.getBoolean("delivered"),j.getBoolean("read")))
            }
        }.onFailure { box.hold(true) }
        publish()
    }
    private fun publish() {
        held = box.held
        replies = box.rows.count { it.agent && !it.read }
        pending = box.unanswered.size
        revision++
    }
    private fun json(e: ChatInbox.Entry) = JSONObject().put("id",e.id).put("text",e.text)
        .put("from",if(e.agent) "agent" else "user").put("time_ms",e.time).put("urgent",e.urgent)
        .put("delivered",e.delivered).put("read",e.read)
    private fun save() {
        publish()
        storage.edit().putLong("next",box.next).putString("state",box.state)
            .putString("messages",JSONArray(box.rows.map(::json)).toString()).apply()
    }
    private fun interrupt(stop: Boolean) {
        held = true
        generation++
        CompanionSignals.gate.stop()
        ReflexEngine.releaseAllPointers()
        if (stop) {
            ReflexEngine.setEnabled(false)
            PhoneController.stopBridgeJobs()
        }
    }
    // Stop queued work without changing an existing user hold or erasing the inbox.
    @Synchronized fun interruptForShutdown() { interrupt(true); publish() }
    @Synchronized fun hold(stop: Boolean) { box.hold(stop); interrupt(stop); save() }
    @Synchronized fun resume(): Boolean {
        if (!box.resume()) return false
        save(); return true
    }
    @Synchronized fun send(text: String, urgent: Boolean) {
        box.append(text,false,urgent)
        if (urgent) interrupt(false)
        save()
    }
    @Synchronized fun clear() { box.clearHistory(); save() }
    @Synchronized fun delete(id: Long) {
        if (box.rows.removeAll { it.id == id && !(!it.agent && it.urgent && !it.read) }) save()
    }
    @Synchronized fun display(markRead: Boolean = true): List<ChatInbox.Entry> {
        if (markRead && replies > 0) {
            box.rows.filter { it.agent }.forEach { it.read=true; it.delivered=true }; save()
        }
        return box.rows.map { it.copy() }
    }
    @Synchronized fun state() = box.state
    @Synchronized fun urgent() = box.urgentPending
    @Synchronized fun attention() = JSONObject().put("required",held || pending > 0)
        .put("unread_count",pending).put("state",box.state).put("priority",if (box.urgentPending) "urgent" else "normal")
        .put("latest_id",box.unanswered.lastOrNull()?.id ?: JSONObject.NULL)
    @Synchronized fun request(method: String, path: String, body: JSONObject): JSONObject {
        val out = JSONObject().put("ok",true)
        when ("$method $path") {
            "GET /chat/status" -> Unit
            "GET /chat/unread", "GET /chat/history" -> {
                val changes = box.unanswered.any { !it.delivered }
                val unread = box.deliver()
                if (changes) save()
                out.put("messages", JSONArray((if (path.endsWith("history")) box.rows else unread).map(::json)))
            }
            "POST /chat/ack" -> {
                val ids = body.getJSONArray("ids")
                require(ids.length() in 1..200)
                box.ack((0 until ids.length()).map { ids.getLong(it) }.toSet())
                lastAckAt = android.os.SystemClock.elapsedRealtime(); save()
            }
            "POST /chat/reply" -> {
                val entry = box.append(body.get("text") as String,true)
                lastReplyAt = android.os.SystemClock.elapsedRealtime(); save(); out.put("id",entry.id)
            }
            else -> throw IllegalArgumentException("Unknown chat operation")
        }
        return out.put("attention",attention())
    }
}
