package ch.threema.app.activities

import android.net.Uri
import ch.threema.app.offline.VoiceTranscript
import ch.threema.app.ui.MediaItem
import ch.threema.domain.protocol.csp.messages.file.FileData
import ch.threema.storage.models.MessageModel
import ch.threema.storage.models.MessageType
import ch.threema.storage.models.data.media.FileDataModel
import io.mockk.mockk
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ForwardAudioTest {
    private val uri = mockk<Uri>(relaxed = true)

    private fun message(
        mime: String,
        filename: String?,
        rendering: Int = FileData.RENDERING_DEFAULT,
        forwarded: Boolean = false,
        listenOnce: Boolean = false,
    ) = MessageModel().apply {
        type = MessageType.FILE
        uid = "recording"
        fileData = FileDataModel(
            mime,
            null,
            1024L,
            filename,
            rendering,
            "caption",
            true,
            mutableMapOf<String, Any>(
                FileDataModel.METADATA_KEY_DURATION to 12.5f,
                FileDataModel.METADATA_KEY_FORWARDED to forwarded,
                FileDataModel.METADATA_KEY_LISTEN_ONCE to listenOnce,
            ),
        )
    }

    @Test
    fun `both direct forwards and editable forwards preserve the original voice rendering`() {
        for (mime in listOf("audio/aac", "audio/mp4", "audio/x-m4a", "audio/opus", "application/ogg")) {
            val original = message(mime, "recording", FileData.RENDERING_MEDIA)
            val item = RecipientListBaseActivity.forwardedItem(uri, "edited", original.fileData)
            assertEquals(MediaItem.TYPE_VOICEMESSAGE, item.type)
            assertEquals(FileData.RENDERING_MEDIA, item.renderingType)
            assertTrue(item.isForwarded)
            assertEquals(12500L, item.durationMs)
            assertNull(item.filename)

            item.prepareAudioPreview()
            assertEquals(MediaItem.TYPE_AUDIO_FILE, item.type)
            assertEquals(FileData.RENDERING_MEDIA, item.renderingType)
            assertFalse(item.sendAsFile())
            assertEquals("edited", item.caption)
            item.startTimeMs = 1000
            item.endTimeMs = 7000
            assertTrue(item.needsTrimming())
            assertEquals(6000L, item.trimmedDurationMs)
        }
    }

    @Test
    fun `old forwarded recorder files get the voice player and survive another forward`() {
        val name = "threema-20261213-121959.aac"
        val old = message("audio/aac", name, forwarded = true)
        assertTrue(old.isDownloadedVoiceMessage())
        assertTrue(VoiceTranscript.isEligible(old))
        val item = RecipientListBaseActivity.forwardedItem(uri, null, old.fileData)
        item.prepareAudioPreview()
        assertFalse(item.sendAsFile())
        assertTrue(item.isForwarded)
        assertFalse(message("audio/aac", name).isDownloadedVoiceMessage())
        assertFalse(message("application/pdf", name, forwarded = true).isDownloadedVoiceMessage())
    }

    @Test
    fun `named recordings remain transcribable attachments even on forward and picker AAC is not voice`() {
        val original = message("audio/aac", "recital.aac", forwarded = true)
        assertFalse(original.isDownloadedVoiceMessage())
        assertTrue(VoiceTranscript.isEligible(original))
        val forwarded = RecipientListBaseActivity.forwardedItem(uri, null, original.fileData)
        forwarded.prepareAudioPreview()
        assertTrue(forwarded.sendAsFile())
        assertEquals("recital.aac", forwarded.filename)
        val picked = MediaItem(uri, "audio/aac", null)
        picked.prepareAudioPreview()
        assertTrue(picked.sendAsFile())
    }

    @Test
    fun `shared audio can be transcribed with provider or filename hints but not after expiry`() {
        for ((mime, name) in listOf(
            "application/octet-stream" to "PTT-20261213-WA0001.OPUS",
            "*/*" to "audio_2026-12-13.ogg",
            "application/ogg" to null,
            "audio/ogg; codecs=opus" to null,
            "audio/opus" to "recording",
            "audio/mpeg" to "interview.mp3",
        )) {
            val share = message(mime, name)
            assertTrue(VoiceTranscript.isEligible(share), mime)
            share.expireStartedAt = 100L
            share.expiresAt = 200L
            assertFalse(VoiceTranscript.isEligible(share))
            assertFalse(VoiceTranscript.isEligible(message(mime, name, listenOnce = true)))
        }
        assertFalse(VoiceTranscript.isEligible(message("audio/midi", "notes.mid")))
        assertFalse(VoiceTranscript.isEligible(message("video/ogg", "film.ogg")))
        assertFalse(VoiceTranscript.isEligible(message("application/octet-stream", "file.ogg.zip")))
    }
}
