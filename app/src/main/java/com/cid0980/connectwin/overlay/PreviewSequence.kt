package com.cid0980.connectwin.overlay

/** Each advance publishes one immutable progress snapshot. No scheduled follow-up taps. */
class PreviewSequence<T>(val items: List<T>, val index: Int = 0) {
    init { require(index in items.indices) }
    val cue: T get() = items[index]
    fun next(): PreviewSequence<T>? =
        if (index == items.lastIndex) null else PreviewSequence(items, index + 1)

    // Allow enough time for text-only previews, plus a short gap after the voice ends.
    fun ready(elapsedMs: Long, quietMs: Long) = elapsedMs >= 3500 && quietMs >= 550
}
