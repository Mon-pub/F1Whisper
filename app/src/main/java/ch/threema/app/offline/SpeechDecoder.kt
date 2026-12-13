package ch.threema.app.offline

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.SystemClock
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.MediaExtractorCompat
import ch.threema.app.voicemessage.OggAudio
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

object SpeechDecoder {
    private const val RATE = 16_000
    private const val ROLL_US = 250_000L
    private const val WAIT_US = 10_000L

    fun durationMs(file: File): Long = withAudioTrack(file) { track ->
        val durationUs = if (track.format.containsKey(MediaFormat.KEY_DURATION)) {
            track.format.getLong(MediaFormat.KEY_DURATION)
        } else {
            0L
        }
        if (durationUs > 0) {
            (durationUs + 999) / 1000
        } else {
            // Some shared recordings report a container duration but no per-track duration.
            val metadata = MediaMetadataRetriever()
            try {
                metadata.setDataSource(file.absolutePath)
                val duration = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                requireNotNull(duration?.takeIf { it > 0 }) { "Missing audio duration" }
            } finally {
                metadata.release()
            }
        }
    }

    private class AudioTrack(
        val format: MediaFormat,
        val seek: (Long) -> Unit,
        val sampleTime: () -> Long,
        val read: (ByteBuffer, Int) -> Int,
        val advance: () -> Boolean,
    )

    @androidx.annotation.OptIn(UnstableApi::class)
    private inline fun <T> withAudioTrack(file: File, block: (AudioTrack) -> T): T {
        // Some Android Ogg extractors reject older Opus headers or omit the track duration.
        // Use the player's seek map and packets together, including after a long-note cut.
        if (OggAudio.isOgg(file)) {
            return OggAudio.withTrack(file) { extractor, format ->
                block(
                    AudioTrack(
                        format,
                        { extractor.seekTo(it, MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC) },
                        { extractor.sampleTime },
                        extractor::readSampleData,
                        extractor::advance,
                    ),
                )
            }
        }
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                if (format.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    extractor.selectTrack(index)
                    return block(
                        AudioTrack(
                            format,
                            { extractor.seekTo(it, MediaExtractor.SEEK_TO_PREVIOUS_SYNC) },
                            { extractor.sampleTime },
                            extractor::readSampleData,
                            extractor::advance,
                        ),
                    )
                }
            }
            error("No audio track")
        } finally {
            extractor.release()
        }
    }

    /** Returns [startMs, endMs) on the media timeline, with silence for missing audio. */
    suspend fun decode(file: File, startMs: Long, endMs: Long): FloatArray {
        // A 30 s caption window can shift by 2 s and include 1.5 s of context at each end.
        require(startMs >= 0 && endMs - startMs in 1L..37_000L)
        currentCoroutineContext().ensureActive()
        val samples = FloatArray(((endMs - startMs) * RATE / 1000).toInt())
        val startUs = startMs * 1000
        withAudioTrack(file) { track ->
            val format = track.format
            // Warm up the decoder before the cut and avoid applying end padding at the cut.
            if (startUs > ROLL_US) {
                track.seek(startUs - ROLL_US)
            }
            val codec = MediaCodec.createDecoderByType(requireNotNull(format.getString(MediaFormat.KEY_MIME)))
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                drain(track, codec, startUs, endMs * 1000 + ROLL_US, samples)
            } finally {
                codec.release()
            }
        }
        return samples
    }

    private suspend fun drain(
        track: AudioTrack,
        codec: MediaCodec,
        startUs: Long,
        inputEndUs: Long,
        samples: FloatArray,
    ) {
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        val deadline = SystemClock.elapsedRealtime() + 120_000
        var lastProgress = SystemClock.elapsedRealtime()
        while (true) {
            currentCoroutineContext().ensureActive()
            val now = SystemClock.elapsedRealtime()
            check(now < deadline && now - lastProgress < 5_000) { "Audio decoder timed out" }
            var fed = false
            if (!inputDone) {
                val index = codec.dequeueInputBuffer(WAIT_US)
                if (index >= 0) {
                    val pts = track.sampleTime()
                    val size = if (pts == -1L || pts >= inputEndUs) {
                        -1
                    } else {
                        track.read(checkNotNull(codec.getInputBuffer(index)), 0)
                    }
                    if (size < 0) {
                        codec.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(index, 0, size, pts, 0)
                        track.advance()
                    }
                    fed = true
                    lastProgress = now
                }
            }

            val index = codec.dequeueOutputBuffer(info, if (fed) 0L else WAIT_US)
            if (index < 0) {
                continue
            }
            try {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val buffer = checkNotNull(codec.getOutputBuffer(index))
                    buffer.order(ByteOrder.nativeOrder())
                    buffer.limit(info.offset + info.size)
                    buffer.position(info.offset)
                    mix(buffer, codec.getOutputFormat(index), info.presentationTimeUs - startUs, samples)
                }
            } finally {
                codec.releaseOutputBuffer(index, false)
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                return
            }
            lastProgress = now
        }
    }

    private fun mix(buffer: ByteBuffer, format: MediaFormat, offsetUs: Long, samples: FloatArray) {
        val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        require(channels > 0 && rate > 0)
        val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            format.getInteger(MediaFormat.KEY_PCM_ENCODING)
        } else {
            AudioFormat.ENCODING_PCM_16BIT
        }
        val bytes = when (encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> 2
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            else -> error("Unsupported PCM encoding: $encoding")
        }

        // Weight each mono frame by its overlap with each 16 kHz sample interval.
        // Anchoring each buffer to its PTS preserves gaps and avoids rounding drift.
        val step = RATE.toDouble() / rate
        var position = offsetUs * (RATE / 1_000_000.0)
        repeat(buffer.remaining() / bytes / channels) {
            if (position >= samples.size) {
                return
            }
            var sum = 0f
            repeat(channels) {
                sum += if (bytes == 2) buffer.short / 32768f else buffer.float
            }
            val mono = (sum / channels).coerceIn(-1f, 1f)
            val end = position + step
            var left = maxOf(0.0, position)
            while (left < end && left < samples.size) {
                val index = left.toInt()
                val right = minOf(end, index + 1.0)
                samples[index] = (samples[index] + mono * (right - left)).toFloat().coerceIn(-1f, 1f)
                left = right
            }
            position = end
        }
    }
}
