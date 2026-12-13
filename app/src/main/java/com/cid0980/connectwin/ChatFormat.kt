package com.cid0980.connectwin

/** Plain data only. No HTML, remote embeds, URL launches or executable content. */
internal object ChatFormat {
    data class Block(val text: String, val language: String? = null)
    private val fence = Regex("^```([a-zA-Z0-9_+.#-]{0,30})\\s*$")
    fun blocks(raw: String): List<Block> {
        val result = mutableListOf<Block>()
        var language: String? = null
        val lines = mutableListOf<String>()
        fun flush() {
            if (lines.isNotEmpty()) result.add(Block(lines.joinToString("\n"),language))
            lines.clear()
        }
        for (line in raw.lines()) {
            val match = fence.matchEntire(line.trim())
            if (language == null && match != null) {
                flush(); language = match.groupValues[1].ifBlank { "Code" }
            } else if (language != null && line.trim() == "```") {
                flush(); language = null
            } else lines.add(line)
        }
        flush()
        return result.ifEmpty { listOf(Block(raw)) }
    }
    fun quote(text: String): String = "> " + text.replace(Regex("\\s+")," ").trim().take(140) + "\n"
    fun matches(text: String, query: String) = text.contains(query.trim(),ignoreCase = true)
}

internal data class TaskSteps(val labels: List<String>, val completed: Int) {
    init {
        require(labels.size in 1..8 && completed in 0..labels.size)
        require(labels.all { it.isNotBlank() && it.length <= 80 })
    }
}
