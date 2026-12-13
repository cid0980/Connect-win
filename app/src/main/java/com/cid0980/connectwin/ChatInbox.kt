package com.cid0980.connectwin

/** Caller serializes access. Acknowledging a message never grants permission to resume. */
internal class ChatInbox(var next: Long = 1, initial: String = "running") {
    data class Entry(val id: Long, val text: String, val agent: Boolean, val urgent: Boolean,
                     val time: Long, var delivered: Boolean = false, var read: Boolean = false)
    val rows = mutableListOf<Entry>()
    var state = initial
        private set
    val held get() = state != "running"
    val unanswered get() = rows.filter { !it.agent && !it.read }
    val urgentPending get() = rows.any { it.urgent && !it.read }
    fun hold(stop: Boolean) { if (stop || state != "stopped") state = if (stop) "stopped" else "paused" }
    fun clearHistory() { rows.removeAll { !it.urgent || it.read } }
    fun resume(): Boolean {
        if (urgentPending) return false
        state = "running"
        return true
    }
    fun append(text: String, agent: Boolean, urgent: Boolean = false): Entry {
        require(text.trim().length in 1..2000 && !(agent && urgent))
        if (rows.size >= 200) {
            val index = rows.indexOfFirst { it.read }
            require(index >= 0) { "Inbox full" }
            rows.removeAt(index)
        }
        val entry = Entry(next++, text.trim(), agent, urgent, System.currentTimeMillis())
        rows.add(entry)
        if (urgent) hold(false)
        return entry
    }
    fun deliver() = unanswered.onEach { it.delivered = true }
    fun ack(ids: Set<Long>) {
        val selected = rows.filter { it.id in ids && !it.agent && it.delivered }
        require(ids.isNotEmpty() && ids.size == selected.size)
        selected.forEach { it.read = true }
    }
}
