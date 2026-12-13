package ch.threema.app.offline

import android.content.Context
import androidx.core.text.BidiFormatter
import ch.threema.app.R
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray

data class CaptionWord(val text: String, val startMs: Long, val endMs: Long, val join: Boolean = false)

data class CaptionResult(val language: String, val words: List<CaptionWord>)

object OfflineSpeech {
    // Keep at most one file recognizer in memory, separate from the live microphone session.
    private val fileRecognizer = Mutex()

    fun modelLanguage(language: String) = when (language) {
        "uz" -> "uz-Latn"
        "zh" -> "zh-Hans"
        "no" -> "no-Bokmål"
        else -> language
    }

    fun load(context: Context, language: String, paragraphs: Boolean = true): Long {
        val pack = OfflinePacks.speechPack(context, language)?.takeIf { it.installed(context) }
            ?: missing(context, language)
        val model = File(pack.folder(context), pack.assets.single().name)
        val shared = OfflinePacks.shared(context).folder(context)
        return SpeechNative.load(
            model.absolutePath,
            shared.resolve("silero_vad.onnx").absolutePath,
            if (paragraphs) shared.resolve("tinypar.tpar").absolutePath else null,
        )
    }

    private fun displayName(context: Context, code: String): String {
        val locale = context.resources.configuration.locales[0]
        val name = Locale.forLanguageTag(code).getDisplayName(locale)
        return BidiFormatter.getInstance(locale).unicodeWrap(name)
    }

    private fun missing(context: Context, code: String): Nothing {
        throw OfflineLanguageException(context.getString(R.string.offline_missing_language, displayName(context, code)))
    }

    suspend fun prepare(context: Context, language: String, onStatus: (String) -> Unit) {
        val pack = OfflinePacks.speechPack(context, language) ?: missing(context, language)
        withContext(Dispatchers.IO) { PackInstaller.install(context, OfflinePacks.shared(context)) }
        OfflinePacks.requirePack(context, pack, displayName(context, language), onStatus)
    }

    suspend fun detect(context: Context, pcm: FloatArray, minConfidence: Float = 0.35f): String? = withContext(Dispatchers.Default) {
        withContext(Dispatchers.IO) { PackInstaller.install(context, OfflinePacks.shared(context)) }
        val shared = OfflinePacks.shared(context).folder(context)
        val lid = File(shared, "tinylid.bin")
        val vad = File(shared, "silero_vad.onnx")
        val detected = SpeechNative.detect(lid.absolutePath, vad.absolutePath, pcm, minConfidence).substringBefore('-')
        val code = when (detected) {
            "nn", "nb" -> "no"
            "iw" -> "he"
            "in" -> "id"
            "", "nospeech", "other", "und" -> return@withContext null
            else -> detected
        }
        if (code !in OfflinePacks.supportedSpeechLanguages(context)) missing(context, code)
        code
    }

    private fun recognize(model: Long, code: String, audio: FloatArray, offset: Long): List<CaptionWord> {
        val words = JSONArray(SpeechNative.transcribe(model, modelLanguage(code), audio))
        return List(words.length()) { i ->
            val word = words.getJSONObject(i)
            CaptionWord(
                word.getString("text"),
                offset + (word.getDouble("start") * 1000).roundToLong(),
                offset + (word.getDouble("end") * 1000).roundToLong(),
                word.optBoolean("join"),
            )
        }
    }

    // Center the cut on the quietest 100 ms near the nominal boundary. On silence
    // prefer the closest cut so a seek and normal playback choose the same window.
    internal fun quietCut(pcm: FloatArray, offsetMs: Long, boundaryMs: Long): Long {
        val samplesPerMs = 16
        val first = maxOf(offsetMs, boundaryMs - 2000)
        val last = minOf(offsetMs + pcm.size / samplesPerMs, boundaryMs + 2000)
        var cut = boundaryMs
        var lowest = Double.POSITIVE_INFINITY
        for (start in first..last - 100 step 50) {
            val index = ((start - offsetMs) * samplesPerMs).toInt()
            var energy = 0.0
            for (i in index until index + 100 * samplesPerMs) energy += pcm[i] * pcm[i]
            val center = start + 50
            if (energy < lowest || (energy == lowest && abs(center - boundaryMs) < abs(cut - boundaryMs))) {
                lowest = energy
                cut = center
            }
        }
        return cut
    }

    suspend fun captions(
        context: Context,
        file: File,
        language: String?,
        startMs: Long,
        endMs: Long,
        onStatus: (String) -> Unit,
    ): CaptionResult = withContext(Dispatchers.Default) {
        val pcm = SpeechDecoder.decode(file, startMs, endMs)
        // The native speech detector can recognize quiet voices well below a fixed peak threshold.
        val code = language ?: detect(context, pcm) ?: return@withContext CaptionResult("", emptyList())
        prepare(context, code, onStatus)
        withContext(Dispatchers.Main) { onStatus(context.getString(R.string.offline_captions_loading)) }
        fileRecognizer.withLock {
            val model = load(context, code, paragraphs = false)
            try {
                currentCoroutineContext().ensureActive()
                CaptionResult(code, recognize(model, code, pcm, startMs))
            } finally {
                SpeechNative.free(model)
            }
        }
    }

    suspend fun transcribe(
        context: Context,
        file: File,
        language: String?,
        onStatus: (String) -> Unit,
        onUpdate: (String, String) -> Unit,
        startMs: Long = 0,
        endMs: Long = Long.MAX_VALUE,
    ) = withContext(Dispatchers.Default) {
        if (language == null) withContext(Dispatchers.Main) { onStatus(context.getString(R.string.offline_detecting)) }
        val duration = minOf(SpeechDecoder.durationMs(file), endMs)
        var first = startMs
        var code = language
        while (code == null && first < duration) {
            val end = minOf(duration, first + 30_000)
            code = detect(context, SpeechDecoder.decode(file, first, end))
            first = end
        }
        val selected = code ?: throw OfflineLanguageException(context.getString(R.string.offline_unidentified))
        prepare(context, selected, onStatus)
        withContext(Dispatchers.Main) { onStatus(context.getString(R.string.voice_transcript_running)) }
        fileRecognizer.withLock {
            val text = StringBuilder()
            val model = load(context, selected)
            try {
                // Let TinyASR keep its own sentence context for ordinary notes. For longer
                // recordings, decode bounded windows and reuse each quiet cut for both sides.
                var start = startMs
                var boundary = startMs + 28_000
                while (start < duration) {
                    currentCoroutineContext().ensureActive()
                    val last = duration - start <= 35_000
                    val offset = maxOf(startMs, start - 1500)
                    val audio = SpeechDecoder.decode(file, offset, if (last) duration else boundary + 3500)
                    val end = if (last) duration else quietCut(audio, offset, boundary)
                    val pcm = if (last) audio else audio.copyOf(((end + 1500 - offset) * 16).toInt())
                    val before = text.length
                    var lineBreak: String? = null
                    for (word in recognize(model, selected, pcm, offset)) {
                        // TinyPar inserts a zero-duration break before a joined word. Keep
                        // them together even if the word's midpoint crosses a window cut.
                        if (word.text.startsWith('\n')) {
                            lineBreak = word.text
                            continue
                        }
                        val separator = lineBreak
                        lineBreak = null
                        val midpoint = (word.startMs + word.endMs) / 2
                        if ((start != startMs && midpoint < start) || (!last && midpoint >= end)) continue
                        if (text.isNotEmpty()) {
                            if (separator != null) {
                                text.append(separator)
                            } else if (!word.join) {
                                text.append(' ')
                            }
                        }
                        text.append(word.text)
                    }
                    if (text.length != before) {
                        withContext(Dispatchers.Main) { onUpdate(text.toString(), selected) }
                    }
                    start = end
                    boundary += 28_000
                }
                if (text.isEmpty()) throw OfflineLanguageException(context.getString(R.string.offline_no_speech))
            } finally {
                SpeechNative.free(model)
            }
        }
    }
}
