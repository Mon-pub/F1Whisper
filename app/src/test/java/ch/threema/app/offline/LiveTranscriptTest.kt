package ch.threema.app.offline

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class LiveTranscriptTest {
    @get:Rule
    val directory = TemporaryFolder()

    @Test
    fun `replay keeps the first sample and every pause through preparation and slow decoding`() = runTest {
        val backlog = LiveAudioBacklog()
        val prepared = CompletableDeferred<Unit>()
        val decode = CompletableDeferred<Unit>()
        val actual = mutableListOf<Int>()
        val expected = mutableListOf<Int>()
        val worker = launch {
            backlog.replay(directory.root, prepare = { sample ->
                // Identification skips quiet frames; replay must not.
                assertEquals(32_000, sample.size)
                assertEquals(1000 / 32768f, sample.first())
                assertEquals(1099 / 32768f, sample.last())
                prepared.await()
                true
            }) { pcm ->
                if (pcm.isEmpty()) {
                    actual += -1
                } else {
                    assertEquals(320, pcm.size)
                    assertTrue(pcm.all { it == pcm.first() })
                    actual += (pcm.first() * 32768).toInt()
                    decode.await()
                }
            }
        }
        val frame = ShortArray(960)
        fun record(values: IntRange) {
            for (value in values) {
                frame.fill(value.toShort()) // AudioRecord reuses one array.
                backlog.offer(frame, frame.size)
                expected += value
                if (value % 100 == 0) testScheduler.runCurrent()
            }
            testScheduler.runCurrent()
        }
        fun pause() {
            backlog.pause()
            expected += -1
        }
        record(1..10)
        record(1000..1099)
        record(1100..1399)
        pause()
        record(1400..1699)
        assertTrue(actual.isEmpty())
        assertTrue(directory.root.listFiles()!!.isEmpty())
        prepared.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(listOf(1), actual)
        pause()
        record(1700..2099)
        decode.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(expected, actual)
        // Continue live after draining more than a megabyte and reclaiming the spool.
        pause()
        record(2100..2110)
        assertEquals(expected, actual)
        worker.cancelAndJoin()
    }

    @Test
    fun `uncertain detection hears a longer sample and replays from the very beginning`() = runTest {
        val backlog = LiveAudioBacklog()
        val probes = mutableListOf<Int>()
        var frames = 0
        val worker = launch {
            backlog.replay(directory.root, prepare = {
                assertEquals(500 / 32768f, it.first())
                probes += it.size
                probes.size == 3
            }) {
                assertEquals((500 + frames) / 32768f, it.first())
                frames++
            }
        }
        repeat(500) { index ->
            backlog.offer(ShortArray(960) { (500 + index).toShort() }, 960)
            if (index % 100 == 99) testScheduler.runCurrent()
        }
        assertEquals(listOf(32_000, 80_000, 160_000), probes)
        assertEquals(500, frames)
        worker.cancelAndJoin()
    }

    @Test
    fun `unidentified short utterance is replayed with its pause after a successful retry`() = runTest {
        val backlog = LiveAudioBacklog()
        val probes = mutableListOf<Float>()
        val actual = mutableListOf<Float?>()
        val worker = launch {
            backlog.replay(directory.root, prepare = {
                probes += it.single()
                probes.size == 2
            }) { actual += it.firstOrNull() }
        }
        backlog.offer(shortArrayOf(1234, 1234), 2)
        backlog.offer(shortArrayOf(1234, 0), 1)
        backlog.pause()
        backlog.offer(shortArrayOf(4321, 4321, 4321), 3)
        backlog.pause()
        testScheduler.runCurrent()
        assertEquals(listOf(1234 / 32768f, 4321 / 32768f), probes)
        assertEquals(listOf(probes[0], null, probes[1], null), actual)
        worker.cancelAndJoin()
    }

    @Test
    fun `finish drains every session after delayed preparation and keeps corrections beyond the preview`() = runTest {
        val backlog = LiveAudioBacklog()
        val prepared = CompletableDeferred<Unit>()
        val finalDecode = CompletableDeferred<Unit>()
        val middle = "middle ".repeat(120).trimEnd()
        val expected = "First $middle Last!"
        var preview: LivePreview.Words? = null
        val result = async {
            val words = LiveWords()
            var session = 0
            backlog.replay(directory.root, prepare = {
                prepared.await()
                true
            }) { pcm ->
                if (pcm.isNotEmpty()) {
                    session = (pcm.single() * 32768).toInt()
                    words.applyEvents("""[{"type":"commit","words":[{"text":"draft"}]}]""")
                } else {
                    val text = when (session) {
                        1000 -> "First"
                        2000 -> middle
                        3000 -> {
                            finalDecode.await()
                            "Last!"
                        }
                        else -> error("Unexpected session")
                    }
                    preview = words.applyEvents("""[{"type":"replace","words":[{"text":"$text"}]}]""")
                    words.endSession()
                }
            }
            words.text()
        }
        backlog.offer(ShortArray(3) { 1000 }, 3)
        backlog.pause()
        testScheduler.runCurrent()
        backlog.offer(ShortArray(3) { 2000 }, 3)
        backlog.pause()
        backlog.offer(ShortArray(3) { 3000 }, 3)
        backlog.finish()
        testScheduler.runCurrent()
        assertFalse(result.isCompleted)
        assertNull(preview)
        prepared.complete(Unit)
        testScheduler.runCurrent()
        assertFalse(result.isCompleted)
        assertEquals(middle.takeLast(512), preview?.committed)
        finalDecode.complete(Unit)
        assertEquals(expected, result.await())
        assertEquals(LivePreview.Words(expected.takeLast(512), ""), preview)
    }

    @Test
    fun `finish probes short recordings and flushes once even when already paused`() = runTest {
        for (paused in listOf(false, true)) {
            val backlog = LiveAudioBacklog()
            backlog.offer(ShortArray(960) { 1234 }, 960)
            if (paused) backlog.pause()
            backlog.finish()
            val actual = mutableListOf<Int>()
            backlog.replay(directory.root, prepare = {
                assertEquals(320, it.size)
                true
            }) { actual += it.size }
            assertEquals(listOf(320, 0), actual)
        }
    }

    @Test
    fun `discard after finish cancels pending preparation without replay`() = runTest {
        val backlog = LiveAudioBacklog()
        val waiting = CompletableDeferred<Unit>()
        var probe: FloatArray? = null
        val worker = launch {
            backlog.replay(directory.root, prepare = {
                probe = it
                waiting.await()
                true
            }) { error("Stopped audio must not reach recognition") }
        }
        backlog.offer(shortArrayOf(1234, 1234, 1234), 3)
        backlog.finish()
        testScheduler.runCurrent()
        assertContentEquals(floatArrayOf(1234 / 32768f), probe)
        worker.cancelAndJoin()
        backlog.cancel()
        assertTrue(directory.root.listFiles()!!.isEmpty())
    }

    @Test
    fun `only committed words survive corrections and pauses`() {
        val words = LiveWords()
        assertEquals(
            LivePreview.Words("Hello", " a friend"),
            words.applyEvents(
                """[{"type":"commit","words":[{"text":"Hello"}]},{"type":"partial","open":[{"text":"a"}],"tail":[{"text":"friend"}]}]""",
            ),
        )
        assertNull(words.applyEvents("""[{"type":"eou","at":1.1}]"""))
        assertEquals(
            LivePreview.Words("Hello", " world"),
            words.applyEvents("""[{"type":"partial","open":[],"tail":[{"text":"world"}]}]"""),
        )
        assertEquals("Hello", words.text())
        assertEquals(
            LivePreview.Words("Hello world!", ""),
            words.applyEvents("""[{"type":"commit","words":[{"text":"world"},{"text":"!","join":true}]}]"""),
        )
        words.endSession()
        words.applyEvents("""[{"type":"commit","words":[{"text":"New"}]}]""")
        assertEquals(
            LivePreview.Words("Hello world! New sentence.", ""),
            words.applyEvents("""[{"type":"replace","words":[{"text":"New"},{"text":"sentence."}]}]"""),
        )
        assertEquals("Hello world! New sentence.", words.text())
    }

    @Test
    fun `short PCM reads retain phase and normalize to mono 16 kHz`() {
        val resampler = SpeechResampler()
        assertContentEquals(floatArrayOf(), resampler.convert(shortArrayOf(-32768, -32768)))
        assertContentEquals(
            floatArrayOf(-1f, 0.5f),
            resampler.convert(shortArrayOf(-32768, 0, 24576, 24576)),
        )
        assertEquals(320, resampler.convert(ShortArray(960)).size)
    }
}
