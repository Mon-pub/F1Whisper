package ch.threema.app.offline

/** Cache keys stay on the 30 s grid. Playback and word ownership use the same actual cuts. */
internal class CaptionTiming {
    private val cuts = mutableMapOf<Long, Long>()

    fun windowAt(position: Long): Long {
        val start = position / WINDOW_MS * WINDOW_MS
        val next = start + WINDOW_MS
        return when {
            position < (cuts[start] ?: start) -> start - WINDOW_MS
            position >= (cuts[next] ?: next) -> next
            else -> start
        }
    }

    // Either neighbor may be requested first after a seek. Keep the cut even if its cues are evicted.
    suspend fun cut(boundary: Long, duration: Long, findQuiet: suspend (Long, Long) -> Long): Long {
        if (boundary == 0L) return 0L
        if (duration > 0 && boundary >= duration) return duration
        return cuts.getOrPut(boundary) {
            val from = boundary - SEARCH_MS
            val until = if (duration > 0) minOf(duration, boundary + SEARCH_MS) else boundary + SEARCH_MS
            findQuiet(from, until)
        }
    }

    companion object {
        const val WINDOW_MS = 30_000L
        const val OVERLAP_MS = 1_500L
        private const val SEARCH_MS = 2_000L

        fun cues(words: List<CaptionWord>, start: Long, end: Long): List<CaptionWord> {
            val cues = mutableListOf<CaptionWord>()
            for (word in words) {
                val midpoint = word.startMs + (word.endMs - word.startMs) / 2
                if (midpoint !in start until end || word.text.isBlank()) continue
                val last = cues.lastOrNull()
                if (last != null &&
                    word.startMs - last.endMs < 650 &&
                    word.endMs - last.startMs <= 3_500 &&
                    last.text.length + word.text.length < 42
                ) {
                    val separator = if (word.join) "" else " "
                    cues[cues.lastIndex] = CaptionWord(last.text + separator + word.text, last.startMs, word.endMs)
                } else {
                    cues.add(word)
                }
            }
            return cues
        }

        // A word can straddle the cut, and a short cue should remain readable across it.
        fun textAt(position: Long, previous: List<CaptionWord>?, current: List<CaptionWord>?, next: List<CaptionWord>?): String? {
            val cue = next?.firstOrNull()?.takeIf { it.startMs <= position }
                ?: current?.lastOrNull { it.startMs <= position }
                ?: previous?.lastOrNull()
            return cue?.takeIf { position >= it.startMs && position < maxOf(it.endMs, it.startMs + 800) }?.text
        }
    }
}
