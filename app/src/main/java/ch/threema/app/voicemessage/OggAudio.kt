@file:Suppress("DEPRECATION") // MediaExtractorCompat in the existing Media3 ExoPlayer dependency.

package ch.threema.app.voicemessage

import android.media.MediaFormat
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.MediaExtractorCompat
import androidx.media3.extractor.ogg.OggExtractor
import ch.threema.app.ui.MediaItem
import ch.threema.app.utils.MimeUtil
import ch.threema.domain.protocol.csp.messages.file.FileData
import java.io.File

/** Shared and decrypted notes often have no extension. Use the same Ogg demuxer as playback. */
@androidx.annotation.OptIn(UnstableApi::class)
object OggAudio {
    private val signature = "OggS".toByteArray()

    internal fun isOgg(file: File): Boolean = file.inputStream().use {
        val header = ByteArray(signature.size)
        it.read(header) == header.size && header.contentEquals(signature)
    }

    internal inline fun <T> withTrack(file: File, block: (MediaExtractorCompat, MediaFormat) -> T): T {
        val extractor = MediaExtractorCompat(OggExtractor.FACTORY, FileDataSource.Factory())
        try {
            extractor.setDataSource(file.absolutePath)
            check(extractor.trackCount > 0) { "No Ogg audio track" }
            extractor.selectTrack(0)
            return block(extractor, extractor.getTrackFormat(0))
        } finally {
            extractor.release()
        }
    }

    /** Called on the share-copy worker, before losing the provider and original display name. */
    @JvmStatic
    fun prepareShare(item: MediaItem, file: File, authority: String?) {
        if (item.type != MediaItem.TYPE_FILE && item.type != MediaItem.TYPE_VOICEMESSAGE) return
        val mime = MimeUtil.normalizeAudioMimeType(item.mimeType, item.filename)
        if (MimeUtil.isAttachedAudioFile(mime)) item.mimeType = mime
        if (MimeUtil.isVideoFile(mime) || item.filename?.endsWith(".ogv", ignoreCase = true) == true) return
        try {
            if (!isOgg(file)) return
            withTrack(file) { _, format ->
                val codec = format.getString(MediaFormat.KEY_MIME) ?: return
                if (!codec.startsWith("audio/")) return
                item.mimeType = MimeUtil.MIME_TYPE_AUDIO_OGG
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    item.durationMs = (format.getLong(MediaFormat.KEY_DURATION) / 1000).coerceAtLeast(0)
                }
                if (codec == MediaFormat.MIMETYPE_AUDIO_OPUS &&
                    format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 1 &&
                    isVoiceShare(authority, item.filename)
                ) {
                    item.type = MediaItem.TYPE_AUDIO_FILE
                    item.renderingType = FileData.RENDERING_MEDIA
                }
            }
        } catch (_: Exception) {
            // An unrecognized container is still shareable as an ordinary attachment.
        }
    }

    internal fun isVoiceShare(authority: String?, filename: String?): Boolean =
        authority?.startsWith("com.whatsapp.") == true ||
            authority?.startsWith("org.telegram.") == true ||
            filename?.startsWith("PTT-", ignoreCase = true) == true ||
            filename?.startsWith("audio_", ignoreCase = true) == true
}
