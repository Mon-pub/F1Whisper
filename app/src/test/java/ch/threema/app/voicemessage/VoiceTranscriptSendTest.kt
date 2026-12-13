package ch.threema.app.voicemessage

import android.content.Context
import androidx.lifecycle.viewModelScope
import app.cash.turbine.test
import ch.threema.app.actions.TextMessageSendAction
import ch.threema.app.messagereceiver.MessageReceiver
import ch.threema.app.offline.OfflinePacks
import ch.threema.app.offline.OfflineSpeech
import ch.threema.app.services.FileService
import ch.threema.app.services.MessageService
import ch.threema.app.test.MainDispatcherRule
import ch.threema.app.utils.ConfigUtils
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import io.mockk.verifySequence
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class VoiceTranscriptSendTest {
    private val dispatcher = StandardTestDispatcher()

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(dispatcher)

    @get:Rule
    val directory = TemporaryFolder()

    private val context = mockk<Context>()
    private val receiver = mockk<MessageReceiver<*>>()
    private val messages = mockk<MessageService>()
    private val sender = mockk<TextMessageSendAction>()
    private val finalWords = CompletableDeferred<String>()
    private lateinit var recording: File
    private lateinit var viewModel: VoiceRecorderViewModel

    @BeforeTest
    fun startRecording() {
        // Use the file-recognition path and the local Android test stub for MediaRecorder.
        mockkStatic(ConfigUtils::class, TextMessageSendAction::class)
        every { ConfigUtils.hasBrokenAudioRecorder() } returns false
        every { TextMessageSendAction.getInstance() } returns sender
        every { sender.sendTextMessage(any(), any(), any()) } returns true
        mockkObject(OfflinePacks, OfflineSpeech)
        every { OfflinePacks.liveEnabled(context) } returns false
        recording = directory.newFile("voice.aac").apply { writeText("original audio") }
        val files = mockk<FileService> {
            every { createTempFile(any(), any()) } returns recording
        }
        coEvery { OfflineSpeech.transcribe(context, recording, null, any(), any(), 0, Long.MAX_VALUE) } coAnswers {
            val update = arg<(String, String) -> Unit>(4)
            update("First", "en")
            update(finalWords.await(), "en")
        }
        viewModel = VoiceRecorderViewModel(context, messages, mockk(), files, receiver)
        viewModel.startRecording()
        dispatcher.scheduler.runCurrent()
        assertTrue((viewModel.state.value.mediaState as MediaState.Record).isRecording)
    }

    @AfterTest
    fun tearDown() {
        if (::viewModel.isInitialized) viewModel.viewModelScope.cancel()
        unmockkObject(OfflinePacks, OfflineSpeech)
        unmockkStatic(ConfigUtils::class, TextMessageSendAction::class)
        verify { messages wasNot Called }
    }

    @Test
    fun `send now waits for the full transcript beyond the rolling preview and sends only once`() = runTest {
        val complete = "First ${"middle ".repeat(120)}last!"
        viewModel.events.test {
            viewModel.useTranscript(sendNow = true)
            testScheduler.runCurrent()
            assertEquals(TranscriptMode.Preparing, viewModel.transcriptMode.value)
            viewModel.useTranscript(sendNow = true)
            viewModel.send()
            testScheduler.runCurrent()
            verify { sender wasNot Called }
            assertRecordingRetained()

            finalWords.complete(complete)
            assertEquals(VoiceRecorderViewModelEvent.Sent, awaitItem())
        }
        verifySequence { sender.sendTextMessage(arrayOf(receiver), complete, any()) }
        assertFalse(recording.exists())
        assertEquals("", viewModel.textDraft)
        assertNull(viewModel.livePreview.value)
    }

    @Test
    fun `background completion closes the recorder when the activity returns`() = runTest {
        openEditor()
        viewModel.sendEditedText()
        viewModel.viewModelScope.coroutineContext.job.children.toList().joinAll()
        assertFalse(recording.exists())
        viewModel.events.test {
            assertEquals(VoiceRecorderViewModelEvent.Sent, awaitItem())
            expectNoEvents()
        }
    }

    @Test
    fun `edited reply follows the text route once even if send is tapped twice`() = runTest {
        viewModel.replyQuoteApiMessageId = "0123456789abcdef"
        openEditor()
        viewModel.textDraft = "  Corrected\nreply!  "
        viewModel.events.test {
            viewModel.sendEditedText()
            viewModel.sendEditedText()
            viewModel.cancelTextEdit()
            viewModel.send()
            assertEquals(TranscriptMode.Sending, viewModel.transcriptMode.value)
            assertEquals(VoiceRecorderViewModelEvent.Sent, awaitItem())
        }
        verifySequence { sender.sendTextMessage(arrayOf(receiver), "> quote #0123456789abcdef\n\nCorrected\nreply!", any()) }
        assertFalse(recording.exists())
    }

    @Test
    fun `blank text and failed delivery keep the draft and voice until a successful retry`() = runTest {
        every { sender.sendTextMessage(any(), any(), any()) } returns false andThen true
        openEditor()
        viewModel.textDraft = " \n\t "
        viewModel.sendEditedText()
        testScheduler.runCurrent()
        verify { sender wasNot Called }
        assertEquals(TranscriptMode.Editing, viewModel.transcriptMode.value)
        assertEquals(" \n\t ", viewModel.textDraft)
        assertRecordingRetained()

        viewModel.textDraft = "My correction"
        viewModel.events.test {
            viewModel.sendEditedText()
            assertEquals(VoiceRecorderViewModelEvent.TextSendFailed, awaitItem())
            assertEquals(TranscriptMode.Editing, viewModel.transcriptMode.value)
            assertEquals("My correction", viewModel.textDraft)
            assertRecordingRetained()
            viewModel.sendEditedText()
            assertEquals(VoiceRecorderViewModelEvent.Sent, awaitItem())
        }
        verify(exactly = 2) { sender.sendTextMessage(arrayOf(receiver), "My correction", any()) }
        assertFalse(recording.exists())
    }

    @Test
    fun `listen once blocks both entering text mode and sending an existing draft`() = runTest {
        viewModel.toggleListenOnce()
        viewModel.useTranscript(sendNow = true)
        viewModel.useTranscript(sendNow = false)
        testScheduler.runCurrent()
        assertEquals(TranscriptMode.Voice, viewModel.transcriptMode.value)
        assertTrue((viewModel.state.value.mediaState as MediaState.Record).isRecording)

        viewModel.toggleListenOnce()
        openEditor()
        viewModel.toggleListenOnce()
        viewModel.sendEditedText()
        testScheduler.runCurrent()
        assertEquals(TranscriptMode.Editing, viewModel.transcriptMode.value)
        assertRecordingRetained()
        verify { sender wasNot Called }
    }

    @Test
    fun `cancel while preparing suppresses late auto-send and cancel editing returns to voice`() = runTest {
        viewModel.useTranscript(sendNow = true)
        testScheduler.runCurrent()
        assertEquals(TranscriptMode.Preparing, viewModel.transcriptMode.value)
        viewModel.cancelTextEdit()
        finalWords.complete("First draft")
        testScheduler.runCurrent()
        assertEquals(TranscriptMode.Voice, viewModel.transcriptMode.value)
        assertEquals("", viewModel.textDraft)

        viewModel.useTranscript(sendNow = false)
        testScheduler.runCurrent()
        assertEquals("First draft", viewModel.textDraft)
        viewModel.textDraft = "Discard this edit"
        viewModel.cancelTextEdit()
        assertEquals(TranscriptMode.Voice, viewModel.transcriptMode.value)
        assertEquals("", viewModel.textDraft)
        assertRecordingRetained()
        verify { sender wasNot Called }
    }

    @Test
    fun `changing trim invalidates the full transcript and sends only the last selection`() = runTest {
        openEditor()
        viewModel.cancelTextEdit()
        coEvery { OfflineSpeech.transcribe(context, recording, null, any(), any(), 1200, 3400) } coAnswers {
            arg<(String, String) -> Unit>(4)("Selected words", "en")
        }
        viewModel.setTrimWindow(500, 4000)
        viewModel.setTrimWindow(1200, 3400)
        viewModel.events.test {
            viewModel.useTranscript(sendNow = true)
            assertEquals(TranscriptMode.Preparing, viewModel.transcriptMode.value)
            assertEquals(VoiceRecorderViewModelEvent.Sent, awaitItem())
        }
        coVerify(exactly = 0) { OfflineSpeech.transcribe(context, recording, null, any(), any(), 500, 4000) }
        verifySequence { sender.sendTextMessage(arrayOf(receiver), "Selected words", any()) }
    }

    private fun openEditor() {
        finalWords.complete("First draft")
        viewModel.useTranscript(sendNow = false)
        dispatcher.scheduler.runCurrent()
        assertEquals(TranscriptMode.Editing, viewModel.transcriptMode.value)
        assertEquals("First draft", viewModel.textDraft)
        verify { sender wasNot Called }
    }

    private fun assertRecordingRetained() {
        assertEquals(MediaState.FinishedRecording(recording), viewModel.state.value.mediaState)
        assertEquals("original audio", recording.readText())
    }
}
