package ch.threema.app.voicemessage

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.MicrophoneDirection
import android.os.Build
import android.os.Process
import android.os.SystemClock
import ch.threema.app.offline.LiveTranscript
import ch.threema.base.utils.getThreemaLogger
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import kotlin.math.sqrt

/** Single microphone for the AAC-in-MP4 voice note and the optional, best-effort PCM tap. */
internal class LiveAudioRecorder(
    private val transcript: LiveTranscript,
    private val onLevel: (Float) -> Unit = {},
    private val onFinished: (End) -> Unit,
) {
    enum class End { STOPPED, LIMIT, ERROR }

    private enum class Command { PAUSE, RESUME, STOP }

    private val commands = LinkedBlockingQueue<Command>()
    private lateinit var mic: AudioRecord
    private lateinit var encoder: MediaCodec
    private lateinit var muxer: MediaMuxer
    private val info = MediaCodec.BufferInfo()
    private var track = -1
    private var samples = 0L
    private var firstTimestampUs: Long? = null
    private var estimatedSize = 0L

    // Permission is checked before launching VoiceRecorderActivity, as for MediaRecorder.
    @SuppressLint("MissingPermission")
    fun start(file: File) {
        try {
            val minBytes = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            check(minBytes > 0)
            mic = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minBytes, RATE / 2)) // At least 250 ms of PCM16.
                .apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) setPrivacySensitive(true)
                }
                .build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                mic.setPreferredMicrophoneDirection(MicrophoneDirection.MIC_DIRECTION_TOWARDS_USER)
            }
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 32_000)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            startMic()
            thread(name = "Voice note capture") {
                val result = try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                    capture()
                } catch (e: Exception) {
                    transcript.cancel()
                    logger.error("Voice note recording failed", e)
                    End.ERROR
                } finally {
                    release()
                }
                onFinished(result)
            }
        } catch (e: Exception) {
            transcript.cancel()
            release()
            throw e
        }
    }

    fun pause() {
        commands.add(Command.PAUSE)
    }

    fun resume() {
        commands.add(Command.RESUME)
    }

    fun stop(keepTranscript: Boolean = false) {
        if (!keepTranscript) transcript.cancel()
        commands.add(Command.STOP)
    }

    private fun startMic() {
        mic.startRecording()
        check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
    }

    private fun capture(): End {
        val frame = ShortArray(RATE / 50) // 20 ms
        var paused = false
        while (estimatedSize < SIZE_LIMIT) {
            when (if (paused) commands.take() else commands.poll()) {
                Command.PAUSE -> {
                    mic.stop()
                    transcript.pause()
                    onLevel(0f)
                    paused = true
                }
                Command.RESUME -> {
                    startMic()
                    paused = false
                }
                Command.STOP -> break
                null -> {
                    val count = mic.read(frame, 0, frame.size)
                    check(count > 0) { "AudioRecord read failed: $count" }
                    encode(frame, count)
                    transcript.offer(frame, count)
                    onLevel(micLevel(frame, count))
                }
            }
        }
        if (!paused) mic.stop()
        transcript.finish()
        val limit = estimatedSize >= SIZE_LIMIT
        if (samples > 0L) {
            encode(frame, 0)
            check(track >= 0)
            muxer.stop()
        }
        return if (limit) End.LIMIT else End.STOPPED
    }

    // Normalize PCM16 RMS, then lift ordinary speech without clipping loud frames.
    private fun micLevel(frame: ShortArray, count: Int): Float {
        var energy = 0L
        for (i in 0 until count) {
            val sample = frame[i].toInt()
            energy += sample * sample
        }
        val rms = sqrt(energy.toDouble() / count) / 32768
        return sqrt(rms).toFloat()
    }

    // Input timestamps advance only for recorded samples, never for wall time spent paused.
    private fun encode(frame: ShortArray, count: Int) {
        val deadline = SystemClock.elapsedRealtime() + 2_000
        var offset = 0
        do {
            check(SystemClock.elapsedRealtime() < deadline) { "AAC input timed out" }
            val index = encoder.dequeueInputBuffer(10_000)
            if (index >= 0) {
                val buffer = checkNotNull(encoder.getInputBuffer(index)).order(ByteOrder.nativeOrder()).asShortBuffer()
                val length = minOf(buffer.remaining(), count - offset)
                buffer.put(frame, offset, length)
                val flags = if (count == 0) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                encoder.queueInputBuffer(index, 0, length * 2, samples * 1_000_000L / RATE, flags)
                samples += length
                offset += length
                if (count == 0) {
                    drain(endOfStream = true)
                    return
                }
            }
            drain(endOfStream = false)
        } while (offset < count || count == 0)
    }

    private fun drain(endOfStream: Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 2_000
        while (true) {
            check(SystemClock.elapsedRealtime() < deadline) { "AAC output timed out" }
            when (val index = encoder.dequeueOutputBuffer(info, if (endOfStream) 10_000L else 0L)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> if (!endOfStream) return
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    check(track == -1)
                    track = muxer.addTrack(encoder.outputFormat)
                    muxer.start()
                }
                else -> if (index >= 0) {
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            // Some AAC encoders account for priming with a negative first timestamp.
                            val first = firstTimestampUs ?: info.presentationTimeUs.also { firstTimestampUs = it }
                            info.presentationTimeUs -= first
                            muxer.writeSampleData(track, checkNotNull(encoder.getOutputBuffer(index)), info)
                            // Allow for MP4 sample-size and timing tables, written at stop.
                            estimatedSize += info.size + 12
                        }
                    } finally {
                        encoder.releaseOutputBuffer(index, false)
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    private fun release() {
        if (::mic.isInitialized) runCatching { mic.release() }
        if (::encoder.isInitialized) runCatching { encoder.release() }
        if (::muxer.isInitialized) runCatching { muxer.release() }
    }

    private companion object {
        val logger = getThreemaLogger("LiveAudioRecorder")
        const val RATE = 48_000
        const val SIZE_LIMIT = 20L * 1024 * 1024 - 64 * 1024
    }
}
