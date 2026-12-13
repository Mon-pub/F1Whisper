package ch.threema.app.offline

/**
 * Synchronous worker-thread API. Paths point to decompressed models; samples are mono 16 kHz.
 * Pair load/free and start/close in finally blocks. finish flushes events but does not close.
 * Feed a stream in order; an active stream retains its model even after free.
 */
object SpeechNative {
    init {
        System.loadLibrary("f1speech")
    }

    external fun detect(lidPath: String, vadPath: String, pcm: FloatArray, minConfidence: Float): String

    external fun load(modelPath: String, vadPath: String, paragraphPath: String?): Long

    external fun free(model: Long)

    /** JSON array of {text,start,end} words in seconds; join=true suppresses a leading space. */
    external fun transcribe(model: Long, language: String, pcm: FloatArray): String

    external fun start(model: Long, language: String): Long

    /** JSON event array. Append commit.words and replace the provisional text with partial.open + tail. */
    external fun push(session: Long, pcm: FloatArray): String

    external fun finish(session: Long): String

    external fun close(session: Long)
}
