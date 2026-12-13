package ch.threema.app.offline

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest

class CaptionTimingTest {
    @Test
    fun `a pause gives the same absolute cut in a full note and a separate boundary probe`() {
        val note = FloatArray(31_500 * 16) { if (it % 2 == 0) 0.2f else -0.2f }
        note.fill(0f, 27_150 * 16, 27_250 * 16)
        // A shorter gap and silence outside the search must not win.
        note.fill(0f, 28_000 * 16, 28_050 * 16)
        note.fill(0f, 30_000 * 16)
        val probe = note.copyOfRange(26_000 * 16, 30_000 * 16)
        assertEquals(37_200L, OfflineSpeech.quietCut(note, 10_000, 38_000))
        assertEquals(37_200L, OfflineSpeech.quietCut(probe, 36_000, 38_000))
        assertEquals(38_000L, OfflineSpeech.quietCut(FloatArray(probe.size), 36_000, 38_000))
    }

    @Test
    fun `seeking to a later window first shares both cuts and keeps reads bounded`() = runTest {
        val timing = CaptionTiming()
        val start = timing.cut(30_000, 90_000) { from, until ->
            assertEquals(28_000L, from)
            assertEquals(32_000L, until)
            from
        }
        val end = timing.cut(60_000, 90_000) { _, until -> until }
        assertEquals(37_000L, end - start + 2 * CaptionTiming.OVERLAP_MS)
        assertEquals(start, timing.cut(30_000, 90_000) { _, _ -> error("already measured") })
        assertEquals(end, timing.cut(60_000, 90_000) { _, _ -> error("already measured") })
        assertEquals(0L, timing.windowAt(start - 1))
        assertEquals(30_000L, timing.windowAt(start))
        assertEquals(30_000L, timing.windowAt(end - 1))
        assertEquals(60_000L, timing.windowAt(end))
    }

    @Test
    fun `first and last boundaries need no probe and a short tail limits the search`() = runTest {
        val timing = CaptionTiming()
        assertEquals(0L, timing.cut(0, 30_250) { _, _ -> error("start of file") })
        assertEquals(30_250L, timing.cut(60_000, 30_250) { _, _ -> error("end of file") })
        timing.cut(30_000, 30_250) { from, until ->
            assertEquals(28_000L, from)
            assertEquals(30_250L, until)
            30_100L
        }
        assertEquals(0L, timing.windowAt(30_099))
        assertEquals(30_000L, timing.windowAt(30_100))
    }

    @Test
    fun `midpoint exactly on the cut belongs only to the next window and shows from word start`() {
        val words = listOf(CaptionWord("crossing", 30_800, 31_200))
        val left = CaptionTiming.cues(words, 0, 31_000)
        val right = CaptionTiming.cues(words, 31_000, 60_000)
        assertEquals(emptyList(), left)
        assertEquals(words, right)
        assertNull(CaptionTiming.textAt(30_799, null, left, right))
        assertEquals("crossing", CaptionTiming.textAt(30_800, null, left, right))
        assertEquals("crossing", CaptionTiming.textAt(31_000, left, right, null))
        assertNull(CaptionTiming.textAt(31_600, left, right, null))
    }

    @Test
    fun `previous cue remains visible across the cut until the next cue takes over`() {
        val words = listOf(CaptionWord("one", 28_800, 29_100), CaptionWord("two", 29_300, 29_800))
        val left = CaptionTiming.cues(words, 0, 29_000)
        val right = CaptionTiming.cues(words, 29_000, 60_000)
        assertEquals(listOf(words.first()), left)
        assertEquals(listOf(words.last()), right)
        assertEquals("one", CaptionTiming.textAt(29_200, left, right, null))
        assertEquals("two", CaptionTiming.textAt(29_300, left, right, null))
        assertNull(CaptionTiming.textAt(35_000, left, right, null))
    }
}
