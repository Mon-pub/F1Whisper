package ch.threema.app.offline

import android.content.Context
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray

internal sealed interface LivePreview {
    data object Detecting : LivePreview
    data class Status(val text: String) : LivePreview
    data object Listening : LivePreview
    data object Unavailable : LivePreview
    data class Words(val committed: String, val partial: String) : LivePreview
}

/** One consumer owns both native handles. Stopping capture never waits for recognition. */
internal class LiveTranscript(
    private val context: Context,
    scope: CoroutineScope,
    private val onPreview: (LivePreview) -> Unit,
) {
    private val audio = LiveAudioBacklog()

    // Keep recognition failures local to the tap, even if nobody requests the text.
    private val job = scope.async(Dispatchers.IO) {
        try {
            Result.success(recognize())
        } catch (e: CancellationException) {
            throw e
        } catch (e: OfflineLanguageException) {
            publishError(e)
            Result.failure(e)
        } catch (e: Exception) {
            publish(LivePreview.Unavailable)
            Result.failure(e)
        } catch (e: LinkageError) {
            publish(LivePreview.Unavailable)
            Result.failure(IllegalStateException(e))
        } finally {
            audio.cancel()
        }
    }

    fun offer(pcm: ShortArray, count: Int) {
        if (job.isActive) audio.offer(pcm, count)
    }

    fun pause() {
        audio.pause()
    }

    /** Called by capture after its last offer. Recognition may still be preparing or decoding. */
    fun finish() {
        audio.finish()
    }

    suspend fun awaitText(): String = job.await().getOrThrow().also { check(it.isNotBlank()) }

    fun cancel() {
        job.cancel()
        audio.cancel()
    }

    private suspend fun publish(preview: LivePreview) {
        withContext(Dispatchers.Main.immediate) { onPreview(preview) }
    }

    private suspend fun publishError(error: OfflineLanguageException) {
        publish(error.message?.let { LivePreview.Status(it) } ?: LivePreview.Unavailable)
    }

    private suspend fun recognize(): String {
        val words = LiveWords()
        lateinit var language: String
        var model = 0L
        var session = 0L
        try {
            audio.replay(context.cacheDir, prepare = { sample ->
                publish(LivePreview.Detecting)
                // A borderline five-second guess can still change with more speech. Wait
                // for the next probe or pause before locking in the pack and replaying.
                val confidence = when {
                    sample.size < 2 * 16_000 -> 0.85f
                    sample.size <= 5 * 16_000 -> 0.75f
                    sample.size < 10 * 16_000 -> 0.60f
                    else -> 0.50f
                }
                language = OfflineSpeech.detect(context, sample, confidence) ?: return@replay false
                val worker = currentCoroutineContext()
                OfflineSpeech.prepare(context, language) { status ->
                    worker.ensureActive()
                    onPreview(LivePreview.Status(status))
                }
                worker.ensureActive()
                model = OfflineSpeech.load(context, language)
                check(model != 0L)
                publish(LivePreview.Listening)
                true
            }) { pcm ->
                if (pcm.isNotEmpty()) {
                    if (session == 0L) {
                        session = SpeechNative.start(model, OfflineSpeech.modelLanguage(language))
                        check(session != 0L)
                    }
                    words.applyEvents(SpeechNative.push(session, pcm))?.let { publish(it) }
                } else if (session != 0L) {
                    words.applyEvents(SpeechNative.finish(session))?.let { publish(it) }
                    SpeechNative.close(session)
                    session = 0L
                    words.endSession()
                }
            }
        } finally {
            // Cancellation skips the final decode. Never free a handle under an in-flight call.
            try {
                if (session != 0L) SpeechNative.close(session)
            } finally {
                if (model != 0L) SpeechNative.free(model)
            }
        }
        return words.text()
    }
}

/**
 * Capture only queues short reads for an independent I/O worker. Detection, download and ASR can
 * all stall without backing up that queue. Only wakeups are conflated, never samples or pauses.
 */
internal class LiveAudioBacklog {
    private val frames = Channel<ShortArray>(250)

    fun offer(pcm: ShortArray, count: Int) = enqueue(pcm.copyOf(count))

    fun pause() = enqueue(ShortArray(0))

    fun finish() = frames.close()

    private fun enqueue(frame: ShortArray) {
        val result = frames.trySend(frame)
        // If even local storage stalls, fail the preview rather than silently omit words.
        if (result.isFailure && !result.isClosed) frames.close(IOException("Live audio write backlog full"))
    }

    fun cancel() = frames.cancel()

    suspend fun replay(directory: File, prepare: suspend (FloatArray) -> Boolean, consume: suspend (FloatArray) -> Unit) {
        val path = File.createTempFile("live-", ".pcm", directory)
        RandomAccessFile(path, "rw").use { file ->
            // Unlink before writing any audio. Closing the descriptor (including process death)
            // releases the storage; no second recording is ever accessible by path.
            check(path.delete())
            val spool = PcmSpool(file)
            val written = Channel<Unit>(Channel.CONFLATED)
            coroutineScope {
                launch {
                    val resampler = SpeechResampler()
                    var inSession = false
                    for (frame in frames) {
                        ensureActive()
                        val pcm = resampler.convert(frame)
                        if (frame.isNotEmpty() && pcm.isEmpty()) continue
                        spool.append(pcm)
                        inSession = pcm.isNotEmpty()
                        written.trySend(Unit)
                    }
                    // Flush like a pause, even with a full input queue or a sub-two-second probe.
                    if (inSession) {
                        spool.append(FloatArray(0))
                        written.trySend(Unit)
                    }
                    written.close()
                }

                val sample = FloatArray(10 * 16_000)
                var target = 2 * 16_000
                var collected = 0
                var ready = false
                for (signal in written) {
                    while (true) {
                        ensureActive()
                        val pcm = spool.read(ready) ?: break
                        if (ready) {
                            consume(pcm)
                            continue
                        }
                        // Only the language probe skips leading quiet. A pause flushes a short probe.
                        if (collected == 0 && pcm.none { it > 0.003f || it < -0.003f }) continue
                        val take = minOf(target - collected, pcm.size)
                        pcm.copyInto(sample, collected, 0, take)
                        collected += take
                        if (pcm.isEmpty() || collected == target) {
                            ready = prepare(sample.copyOf(collected))
                            when {
                                ready -> spool.rewind()
                                pcm.isEmpty() || collected == sample.size -> {
                                    collected = 0
                                    target = 2 * 16_000
                                }
                                target == 2 * 16_000 -> target = 5 * 16_000
                                else -> target = sample.size
                            }
                        }
                    }
                }
            }
        }
    }
}

/** One length-prefixed 20 ms frame per record; zero length marks a pause. Only I/O workers lock. */
private class PcmSpool(private val file: RandomAccessFile) {
    private val buffer = ByteBuffer.allocate(320 * Float.SIZE_BYTES)
    private var offset = 0L

    @Synchronized
    fun append(pcm: FloatArray) {
        file.seek(file.length())
        file.writeShort(pcm.size)
        buffer.asFloatBuffer().put(pcm)
        file.write(buffer.array(), 0, pcm.size * Float.SIZE_BYTES)
    }

    fun rewind() {
        offset = 0L
    }

    @Synchronized
    fun read(ready: Boolean): FloatArray? {
        if (offset == file.length()) {
            // Reclaim the backlog once ASR catches up. Don't truncate every 20 ms.
            if (ready && offset >= 1024 * 1024) {
                file.setLength(0)
                offset = 0L
            }
            return null
        }
        file.seek(offset)
        val pcm = FloatArray(file.readUnsignedShort())
        file.readFully(buffer.array(), 0, pcm.size * Float.SIZE_BYTES)
        buffer.asFloatBuffer().get(pcm)
        offset = file.filePointer
        return pcm
    }
}

/** Average each group of three 48 kHz mono samples, carrying short reads across frame boundaries. */
internal class SpeechResampler {
    private var sum = 0
    private var count = 0

    fun convert(frame: ShortArray): FloatArray {
        val pcm = FloatArray((count + frame.size) / 3)
        var index = 0
        for (sample in frame) {
            sum += sample
            if (++count == 3) {
                pcm[index++] = sum / (3 * 32768f)
                sum = 0
                count = 0
            }
        }
        return pcm
    }
}

/** Keep all commits, but only copy the rolling tail for live previews. */
internal class LiveWords {
    private val committed = StringBuilder()
    private var sessionStart = 0
    private var partial = ""

    fun text(): String = committed.toString()

    fun endSession() {
        sessionStart = committed.length
        partial = ""
    }

    fun applyEvents(json: String): LivePreview.Words? {
        if (json == "[]") return null
        val events = JSONArray(json)
        var changed = false
        for (i in 0 until events.length()) {
            val event = events.getJSONObject(i)
            when (val type = event.getString("type")) {
                "commit", "replace" -> {
                    if (type == "replace") committed.setLength(sessionStart)
                    committed.appendWords(event.getJSONArray("words"))
                    partial = ""
                }
                "partial" -> partial = buildString {
                    val prefix = committed.lastOrNull()
                    appendWords(event.getJSONArray("open"), prefix)
                    appendWords(event.getJSONArray("tail"), prefix)
                }
                else -> continue
            }
            changed = true
        }
        if (!changed) return null
        return LivePreview.Words(committed.substring(maxOf(0, committed.length - PREVIEW_LENGTH)), partial)
    }

    private fun StringBuilder.appendWords(words: JSONArray, prefix: Char? = null) {
        for (i in 0 until words.length()) {
            val word = words.getJSONObject(i)
            val text = word.getString("text")
            val last = lastOrNull() ?: prefix
            if (last != null && !last.isWhitespace() && !text.startsWith('\n') && !word.optBoolean("join")) append(' ')
            append(text)
        }
    }

    companion object {
        const val PREVIEW_LENGTH = 512
    }
}
