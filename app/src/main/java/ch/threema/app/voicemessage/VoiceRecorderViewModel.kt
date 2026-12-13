package ch.threema.app.voicemessage

import android.content.Context
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.text.format.DateUtils
import androidx.annotation.StringRes
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ch.threema.app.R
import ch.threema.app.actions.SendAction
import ch.threema.app.actions.TextMessageSendAction
import ch.threema.app.messagereceiver.MessageReceiver
import ch.threema.app.offline.LivePreview
import ch.threema.app.offline.LiveTranscript
import ch.threema.app.offline.LiveWords
import ch.threema.app.offline.OfflineLanguageException
import ch.threema.app.offline.OfflinePacks
import ch.threema.app.offline.OfflineSpeech
import ch.threema.app.preference.service.PreferenceService
import ch.threema.app.services.FileService
import ch.threema.app.services.MessageService
import ch.threema.app.ui.MediaItem
import ch.threema.app.utils.MediaPlayerStateWrapper
import ch.threema.app.utils.MimeUtil
import ch.threema.app.utils.QuoteUtil
import ch.threema.app.voicemessage.VoiceRecorderActivity.Companion.VOICE_MESSAGE_FILE_EXTENSION
import ch.threema.base.utils.getThreemaLogger
import ch.threema.logging.logAndReportError
import java.io.File
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val logger = getThreemaLogger("VoiceRecorderViewModel")

internal enum class TranscriptMode { Voice, Preparing, Editing, Sending }

class VoiceRecorderViewModel(
    private val appContext: Context,
    private val messageService: MessageService,
    private val preferenceService: PreferenceService,
    private val fileService: FileService,
    private val messageReceiver: MessageReceiver<*>,
) : ViewModel() {

    // Recognition may finish while the Activity is stopped. Deliver the send result once on return.
    private val _events = Channel<VoiceRecorderViewModelEvent>(Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    private val _state: MutableStateFlow<VoiceRecorderScreenState> = MutableStateFlow(VoiceRecorderScreenState.initial())
    val state: StateFlow<VoiceRecorderScreenState> = _state

    // Keep speech out of the logged screen state, saved state and outgoing MediaItem.
    private val _livePreview = MutableStateFlow<LivePreview?>(null)
    internal val livePreview: StateFlow<LivePreview?> = _livePreview
    private val _transcriptMode = MutableStateFlow(TranscriptMode.Voice)
    internal val transcriptMode: StateFlow<TranscriptMode> = _transcriptMode
    internal var textDraft = ""
    private var sendWhenReady = false
    private var transcript: LiveTranscript? = null
    private var preparing: Job? = null
    private var finalText: String? = null

    @Volatile
    private var sendingAudio = false

    @Volatile
    internal var micLevel = 0f
        private set

    private var liveRecorder: LiveAudioRecorder? = null
    private var afterLiveStop: (() -> Unit)? = null

    // F1Whisper: user-chosen trim window (start/end, in ms). Defaults to no trim (the full clip).
    // [trimEndMs] == TRIM_END_UNSET means "until the end of the recording".
    private var trimStartMs: Long = 0L
    private var trimEndMs: Long = TRIM_END_UNSET

    // F1Whisper: when this voice note is being recorded as a reply to a quoted message, the quoted
    // message's 16-hex apiMessageId (set by the activity from the launching intent). Applied to the
    // sent MediaItem so the voice answer carries the reply-quote E2E via "qi". Null when not replying.
    var replyQuoteApiMessageId: String? = null

    private var mediaRecorder: MediaRecorder? = null
    var mediaPlayer: MediaPlayerStateWrapper? = null
        private set

    private var recordingTimerJob: Job? = null

    private val onStopRecordingListener = object : AudioRecorder.OnStopListener {
        override fun onRecordingReachedMaxDuration() {
            viewModelScope.launch {
                _events.send(VoiceRecorderViewModelEvent.RecorderReachedMaxDuration)
            }
        }

        override fun onRecordingReachedMaxFileSize() {
            viewModelScope.launch {
                _events.send(VoiceRecorderViewModelEvent.RecorderReachedMaxFileSize)
            }
        }

        override fun onRecordingError() {
            viewModelScope.launch {
                _events.send(VoiceRecorderViewModelEvent.RecorderError)
            }
        }
    }

    fun startRecording() {
        val currentMediaRecordState = _state.value.mediaState
        if (currentMediaRecordState !is MediaState.Record || currentMediaRecordState.isRecording) {
            return
        }
        logger.info("Start recording")
        viewModelScope.launch {
            val outputFile: File = try {
                createAudioOutputFile()
            } catch (e: IOException) {
                logger.error("Failed to create temp audio file", e)
                _events.send(VoiceRecorderViewModelEvent.FailedToCreateAudioOutputFile)
                return@launch
            }
            if (!outputFile.exists()) {
                logger.logAndReportError("Output file {} does not exist after creating it", outputFile)
                _events.send(VoiceRecorderViewModelEvent.FailedToOpenAudioRecorder)
                return@launch
            }
            logger.info("Created recording output file {}", outputFile)
            try {
                if (!startLiveRecording(outputFile)) {
                    val audioRecorder = AudioRecorder().apply {
                        setOnStopListener(onStopRecordingListener)
                    }
                    mediaRecorder = audioRecorder.prepare(outputFile)
                    mediaRecorder?.start()
                }
            } catch (e: Exception) {
                _livePreview.value = null
                _events.send(VoiceRecorderViewModelEvent.FailedToOpenAudioRecorder)
                logger.error("AudioRecorder exception occurred", e)
                runCatching {
                    mediaRecorder?.reset()
                    mediaRecorder?.release()
                    mediaRecorder = null
                }
                return@launch
            }
            _state.value = _state.value.copy(
                mediaState = MediaState.Record(
                    file = outputFile,
                    isRecording = true,
                    duration = Duration.ZERO,
                ),
            )
            startOrResumeRecordingTimer()
        }
    }

    private fun startLiveRecording(file: File): Boolean {
        val enabled = try {
            OfflinePacks.liveEnabled(appContext)
        } catch (e: Exception) {
            logger.warn("Cannot check live speech availability; using MediaRecorder", e)
            false
        }
        if (!enabled) return false
        _livePreview.value = LivePreview.Detecting
        val stream = LiveTranscript(appContext, viewModelScope) { _livePreview.value = it }
        transcript = stream
        val recorder = LiveAudioRecorder(stream, onLevel = { micLevel = it }) { result ->
            viewModelScope.launch {
                liveRecorder = null
                stopping = false
                micLevel = 0f
                val next = afterLiveStop
                afterLiveStop = null
                if (result == LiveAudioRecorder.End.ERROR) {
                    cancelTranscript()
                    _state.value = VoiceRecorderScreenState.initial()
                    _events.send(VoiceRecorderViewModelEvent.RecorderError)
                    return@launch
                }
                _state.update { it.copy(mediaState = MediaState.FinishedRecording(file)) }
                if (transcript != null) prepareTranscript(file)
                if (next != null) {
                    next()
                } else if (result == LiveAudioRecorder.End.LIMIT && _transcriptMode.value == TranscriptMode.Voice) {
                    _events.send(VoiceRecorderViewModelEvent.RecorderReachedMaxFileSize)
                }
            }
        }
        return try {
            recorder.start(file)
            liveRecorder = recorder
            true
        } catch (e: Exception) {
            logger.warn("Live capture unavailable; using MediaRecorder", e)
            transcript = null
            _livePreview.value = LivePreview.Unavailable
            false
        }
    }

    // Never open the output for trim, playback or send until the worker has finalized the MP4.
    private var stopping = false

    private fun stopLiveRecording(keepTranscript: Boolean = true, next: (() -> Unit)? = null) {
        if (stopping) return
        stopping = true
        afterLiveStop = next
        recordingTimerJob?.cancel()
        liveRecorder?.stop(keepTranscript)
        if (!keepTranscript) cancelTranscript()
    }

    // Keep the full text in the ViewModel only. The animated live preview is a short rolling
    // window and may still contain provisional words when the user taps Send as text.
    private fun prepareTranscript(file: File, trimmed: Boolean = false) {
        preparing?.cancel()
        finalText = null
        val source = transcript
        val start = trimStartMs
        val end = trimEndMs.takeUnless { it == TRIM_END_UNSET } ?: Long.MAX_VALUE
        preparing = viewModelScope.launch {
            try {
                if (trimmed) delay(350)
                val streamed = try {
                    if (trimmed) null else source?.awaitText()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: IllegalStateException) {
                    // A very short recording may end before live language detection is confident.
                    null
                }
                val complete = streamed ?: run {
                    var words = ""
                    OfflineSpeech.transcribe(
                        appContext,
                        file,
                        language = null,
                        onStatus = { _livePreview.value = LivePreview.Status(it) },
                        onUpdate = { text, _ -> words = text },
                        startMs = start,
                        endMs = end,
                    )
                    words
                }
                check(complete.isNotBlank())
                finalText = complete
                _livePreview.value = LivePreview.Words(complete.takeLast(LiveWords.PREVIEW_LENGTH), "")
                if (_transcriptMode.value == TranscriptMode.Preparing) useFinalText(complete)
            } catch (e: CancellationException) {
                throw e
            } catch (_: LinkageError) {
                _livePreview.value = LivePreview.Unavailable
                _transcriptMode.value = TranscriptMode.Voice
            } catch (e: Exception) {
                _livePreview.value = LivePreview.Status(
                    (e as? OfflineLanguageException)?.message ?: appContext.getString(R.string.offline_no_speech),
                )
                _transcriptMode.value = TranscriptMode.Voice
            } finally {
                if (source === transcript) transcript = null
            }
        }
    }

    private fun cancelTranscript() {
        preparing?.cancel()
        transcript?.cancel()
        transcript = null
        finalText = null
        textDraft = ""
        _livePreview.value = null
    }

    internal fun useTranscript(sendNow: Boolean) {
        if (_state.value.listenOnce || sendingAudio || afterLiveStop != null || _transcriptMode.value != TranscriptMode.Voice) return
        val media = _state.value.mediaState
        val file = media.file ?: return
        if (media is MediaState.Playback) pausePlayback()
        sendWhenReady = sendNow
        _transcriptMode.value = TranscriptMode.Preparing
        when {
            liveRecorder != null -> stopLiveRecording()
            finalText != null -> useFinalText(checkNotNull(finalText))
            preparing?.isActive == true -> Unit
            else -> {
                if (media is MediaState.Record) stopRecording()
                prepareTranscript(file)
            }
        }
    }

    private fun useFinalText(complete: String) {
        textDraft = complete
        _transcriptMode.value = TranscriptMode.Editing
        if (sendWhenReady) sendEditedText()
    }

    internal fun cancelTextEdit() {
        if (_transcriptMode.value == TranscriptMode.Sending) return
        sendWhenReady = false
        textDraft = ""
        _transcriptMode.value = TranscriptMode.Voice
    }

    internal fun sendEditedText() {
        if (_transcriptMode.value != TranscriptMode.Editing || textDraft.isBlank() || _state.value.listenOnce) return
        val file = _state.value.mediaState.file ?: return
        val body = textDraft.trim()
        val text = replyQuoteApiMessageId?.let { QuoteUtil.quote(body, it) } ?: body
        _transcriptMode.value = TranscriptMode.Sending
        releaseMediaPlayer()
        _state.update { it.copy(mediaState = MediaState.FinishedRecording(file)) }
        viewModelScope.launch {
            // Same split, distribution-list and delivery behavior as a typed chat message.
            val sent = try {
                withContext(Dispatchers.IO) {
                    TextMessageSendAction.getInstance().sendTextMessage(arrayOf(messageReceiver), text, object : SendAction.ActionHandler {})
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (sent) {
                cancelTranscript()
                if (!file.delete()) logger.warn("Could not remove unused voice recording")
                _events.send(VoiceRecorderViewModelEvent.Sent)
            } else {
                _transcriptMode.value = TranscriptMode.Editing
                _events.send(VoiceRecorderViewModelEvent.TextSendFailed)
            }
        }
    }

    private fun startOrResumeRecordingTimer() {
        val currentMediaRecordState = _state.value.mediaState
        if (currentMediaRecordState !is MediaState.Record || !currentMediaRecordState.isRecording || recordingTimerJob?.isActive == true) {
            return
        }
        recordingTimerJob = viewModelScope.launch {
            while (isActive) {
                delay(1.seconds)
                val currentState = _state.value
                if (currentState.mediaState is MediaState.Record && currentState.mediaState.isRecording) {
                    _state.compareAndSet(
                        expect = currentState,
                        update = currentState.copy(
                            mediaState = currentState.mediaState.copy(
                                duration = currentState.mediaState.duration + 1.seconds,
                            ),
                        ),
                    )
                } else {
                    break
                }
            }
        }
    }

    fun pauseRecording() {
        if (stopping) return
        val currentMediaRecordState = _state.value.mediaState
        if (currentMediaRecordState !is MediaState.Record || !currentMediaRecordState.isRecording) {
            return
        }
        logger.info("Pause recording")
        try {
            liveRecorder?.pause()
            mediaRecorder?.pause()
        } catch (e: Exception) {
            logger.error("Exception while pausing recording", e)
        }
        _state.value = _state.value.copy(
            mediaState = currentMediaRecordState.copy(
                isRecording = false,
            ),
        )
    }

    fun resumeRecording() {
        if (stopping) return
        val currentMediaRecordState = _state.value.mediaState
        if (currentMediaRecordState !is MediaState.Record || currentMediaRecordState.isRecording) {
            return
        }
        logger.info("Resume recording")
        try {
            liveRecorder?.resume()
            mediaRecorder?.resume()
        } catch (e: Exception) {
            logger.error("Exception while resuming recording", e)
        }
        _state.value = _state.value.copy(
            mediaState = currentMediaRecordState.copy(
                isRecording = true,
            ),
        )
        startOrResumeRecordingTimer()
    }

    fun stopRecording() {
        if (liveRecorder != null) {
            stopLiveRecording()
            return
        }
        val currentMediaRecordState = _state.value.mediaState
        if (currentMediaRecordState !is MediaState.Record) {
            return
        }
        val audioOutputFile = currentMediaRecordState.file
        logger.info("Stop recording")
        try {
            mediaRecorder?.let { recorder ->
                recorder.stop()
                logger.info("Stopped recording to {} with {}", audioOutputFile, recorder)
                if (audioOutputFile != null && !audioOutputFile.exists()) {
                    logger.logAndReportError("Output file does not exist after stopping recording")
                }
            }
        } catch (e: Exception) {
            logger.error("Exception while stopping recording", e)
        }
        releaseMediaRecorder()
        if (audioOutputFile != null) {
            _state.update { previousState ->
                previousState.copy(
                    mediaState = MediaState.FinishedRecording(
                        file = audioOutputFile,
                    ),
                )
            }
            // MediaRecorder fallback has no PCM tap. Decode its completed file on review.
            if (_livePreview.value == LivePreview.Unavailable && _transcriptMode.value == TranscriptMode.Voice) {
                prepareTranscript(audioOutputFile)
            }
        }
    }

    fun startPlayback() {
        val currentMediaFinishedRecordingState = _state.value.mediaState
        if (currentMediaFinishedRecordingState !is MediaState.FinishedRecording) {
            return
        }
        val mediaPlayer = MediaPlayerStateWrapper().apply {
            if (_state.value.scoAudioState == AudioManager.SCO_AUDIO_STATE_CONNECTED) {
                setAudioStreamType(AudioManager.STREAM_VOICE_CALL)
            } else {
                setAudioStreamType(AudioManager.STREAM_MUSIC)
            }
        }
        logger.info("Initializing media player")
        try {
            mediaPlayer.apply {
                setDataSource(appContext, currentMediaFinishedRecordingState.file.toUri())
                setOnPreparedListener { player: MediaPlayer ->
                    mediaPlayer.start()
                    logger.info("Started media player {}", player)
                    _state.value = _state.value.copy(
                        mediaState = MediaState.Playback(
                            file = currentMediaFinishedRecordingState.file,
                            isPlaying = true,
                            duration = player.duration.coerceAtLeast(0).milliseconds,
                        ),
                    )
                }
                setOnCompletionListener { player: MediaPlayer ->
                    _state.value = _state.value.let { state ->
                        if (state.mediaState is MediaState.Playback) {
                            state.copy(
                                mediaState = state.mediaState.copy(
                                    isPlaying = false,
                                ),
                            )
                        } else {
                            state
                        }
                    }
                    viewModelScope.launch {
                        _events.send(VoiceRecorderViewModelEvent.PlaybackFinished(player.duration))
                    }
                }
                prepare()
            }
            this@VoiceRecorderViewModel.mediaPlayer = mediaPlayer
        } catch (e: Exception) {
            viewModelScope.launch {
                _events.send(VoiceRecorderViewModelEvent.FailedToPlayRecording)
            }
            logger.error("Failed to play recording", e)
            releaseMediaPlayer()
        }
    }

    fun pausePlayback() {
        val currentMediaPlaybackState = _state.value.mediaState
        val mediaPlayer = this.mediaPlayer
        if (currentMediaPlaybackState !is MediaState.Playback || !currentMediaPlaybackState.isPlaying || mediaPlayer == null) {
            return
        }
        logger.info("Pause media player {}", mediaPlayer)
        try {
            mediaPlayer.pause()
        } catch (e: Exception) {
            logger.error("Exception while pausing media player {}", mediaPlayer, e)
        }
        _state.value = _state.value.copy(
            mediaState = currentMediaPlaybackState.copy(isPlaying = false),
        )
    }

    fun seekPlaybackTo(duration: Duration) {
        val currentMediaPlaybackState = _state.value.mediaState
        val mediaPlayer = this.mediaPlayer
        if (currentMediaPlaybackState !is MediaState.Playback || mediaPlayer == null) {
            return
        }
        logger.info("Seek media player {} to {}", mediaPlayer, duration)
        if (duration > currentMediaPlaybackState.duration) {
            logger.warn("Cant seek media player to a frame exceeding its total duration")
            return
        }
        mediaPlayer.seekTo(
            /* msec = */
            duration.inWholeMilliseconds.toInt(),
        )
    }

    fun resumePlayback() {
        val currentMediaPlaybackState = _state.value.mediaState
        val mediaPlayer = this.mediaPlayer
        if (currentMediaPlaybackState !is MediaState.Playback || currentMediaPlaybackState.isPlaying || mediaPlayer == null) {
            return
        }
        logger.info("Resume media player {}", mediaPlayer)
        try {
            mediaPlayer.start()
        } catch (e: Exception) {
            logger.error("Exception while resuming media player {}", mediaPlayer, e)
        }
        _state.value = _state.value.copy(
            mediaState = currentMediaPlaybackState.copy(isPlaying = true),
        )
    }

    fun onPause() {
        when (_state.value.mediaState) {
            is MediaState.Record -> pauseRecording()
            is MediaState.Playback -> pausePlayback()
            else -> {}
        }
    }

    /**
     * Toggle the "listen once" flag. When enabled, the resulting voice message can be played a
     * single time by the recipient before being deleted (client-side, best-effort enforcement).
     */
    fun toggleListenOnce() {
        val newValue = !_state.value.listenOnce
        logger.info("Toggle listen once to {}", newValue)
        _state.value = _state.value.copy(listenOnce = newValue)
    }

    /**
     * F1Whisper: set the user-chosen trim window (in ms from the start of the recording). The clip
     * is losslessly cropped to this window on send. Pass [startMs] == 0 and [endMs] == [TRIM_END_UNSET]
     * (or the full duration) to keep the whole clip.
     */
    fun setTrimWindow(startMs: Long, endMs: Long) {
        if (trimStartMs == startMs && trimEndMs == endMs) return
        trimStartMs = startMs.coerceAtLeast(0L)
        trimEndMs = endMs
        if (_livePreview.value != null && _transcriptMode.value == TranscriptMode.Voice) {
            val file = _state.value.mediaState.file ?: return
            cancelTranscript()
            _livePreview.value = LivePreview.Detecting
            prepareTranscript(file, trimmed = true)
        }
    }

    fun send() {
        if (_transcriptMode.value != TranscriptMode.Voice || sendingAudio) return
        if (liveRecorder != null) {
            stopLiveRecording(keepTranscript = false, next = ::send)
            return
        }
        val currentMediaState = _state.value.mediaState
        if (currentMediaState is MediaState.Record) {
            cancelTranscript()
            stopRecording()
        } else if (currentMediaState is MediaState.Playback) {
            releaseMediaPlayer()
        }

        val file = currentMediaState.file ?: run {
            logger.warn("Audio output file is null")
            viewModelScope.launch {
                _events.send(VoiceRecorderViewModelEvent.FailedToDetermineDuration)
            }
            return
        }

        // Snapshot the trim window + listen-once flag before going off-thread.
        val startMs = trimStartMs
        val endMs = trimEndMs
        val listenOnce = _state.value.listenOnce
        sendingAudio = true

        // Determining the duration (MediaPlayer) and the lossless crop (MediaExtractor/MediaMuxer)
        // are I/O-bound, so run them off the main thread.
        viewModelScope.launch(Dispatchers.IO) {
            val audioFileDuration = getDurationFromFile(file)
            if (audioFileDuration == Duration.ZERO) {
                sendingAudio = false
                _events.send(VoiceRecorderViewModelEvent.FailedToDetermineDuration)
                return@launch
            }

            // F1Whisper: crop the recording to the chosen window before sending, if the user trimmed
            // it. The crop is a lossless per-container copy (AAC remux / MP3 frame-cut / WAV PCM-cut /
            // Opus page-copy) via [AudioTrimmer] - no re-encode.
            //
            // CRITICAL FAIL-SAFE (data/privacy): the user explicitly asked to trim, so if the crop
            // cannot be performed we ABORT the send entirely - we send NOTHING - and surface a clear
            // error so the user can retry or remove the trim. We must NEVER silently send the
            // untrimmed original after a trim request: that would transmit more audio than the user
            // intended to share. This mirrors MessageServiceImpl.trimAudio() for attached audio files.
            //
            // The voice send path reads the raw file and reports [MediaItem.durationMs] directly (it
            // has no audio-trim machinery), so we point the MediaItem at the cropped file and report
            // the trimmed duration here.
            val fullDurationMs = audioFileDuration.inWholeMilliseconds
            val resolvedEndMs = if (endMs == TRIM_END_UNSET) fullDurationMs else endMs
            val isTrimmed = startMs > 0L || resolvedEndMs < fullDurationMs
            var sendFile = file
            var sendDurationMs = fullDurationMs
            if (isTrimmed) {
                // Pick the precise abort message before attempting the crop: an unsupported container
                // gets "format not supported", anything else gets the generic "couldn't trim". This
                // matches the attached-audio fail-safe so the UX is identical across both flows.
                val method = AudioTrimmer.getTrimMethod(appContext, file.toUri())
                if (method == AudioTrimmer.TrimMethod.UNSUPPORTED) {
                    logger.warn("Voice message container is not losslessly trimmable; aborting send (fail-safe)")
                    abortSendAfterTrimFailure(file, R.string.audio_trim_not_supported)
                    return@launch
                }
                val croppedFile = cropRecording(file, startMs, resolvedEndMs)
                if (croppedFile != null) {
                    sendFile = croppedFile
                    sendDurationMs = (resolvedEndMs - startMs).coerceAtLeast(DateUtils.SECOND_IN_MILLIS)
                } else {
                    // The user requested a trim that could not be performed. ABORT - send NOTHING.
                    // Never fall back to the untrimmed original.
                    logger.warn("Voice message trim failed; aborting send (fail-safe) - the untrimmed clip is NOT sent")
                    abortSendAfterTrimFailure(file, R.string.audio_trim_failed)
                    return@launch
                }
            }

            val mediaItem = MediaItem(sendFile.toUri(), MimeUtil.MIME_TYPE_AUDIO_AAC, null).apply {
                durationMs = sendDurationMs.coerceAtLeast(
                    minimumValue = DateUtils.SECOND_IN_MILLIS,
                )
                isListenOnce = listenOnce
                // F1Whisper: carry the reply-quote when this voice note answers a quoted message.
                quotedMessageId = replyQuoteApiMessageId
            }
            messageService.sendMediaAsync(
                /* mediaItems = */
                listOf(mediaItem),
                /* messageReceivers = */
                listOf(messageReceiver),
            )
            withContext(Dispatchers.Main) { cancelTranscript() }
            _events.send(VoiceRecorderViewModelEvent.Sent)
        }
    }

    /**
     * F1Whisper: losslessly crop [sourceFile] to the [startMs, endMs] window into a new temp file.
     *
     * @return the cropped [File], or null if cropping failed. On null the caller MUST abort the
     * send (fail-safe); it must NEVER send the untrimmed original after a trim request.
     */
    private fun cropRecording(sourceFile: File, startMs: Long, endMs: Long): File? {
        return try {
            val croppedFile = fileService.createTempFile(
                prefix = "voice-trimmed-",
                suffix = VOICE_MESSAGE_FILE_EXTENSION,
            )
            val trimmer = AudioTrimmer(appContext, sourceFile.toUri(), startMs, endMs)
            if (trimmer.trim(croppedFile)) {
                croppedFile
            } else {
                if (croppedFile.exists() && !croppedFile.delete()) {
                    logger.warn("Failed to delete unused trim temp file")
                }
                null
            }
        } catch (e: IOException) {
            logger.error("Failed to create temp file for trimmed voice message", e)
            null
        }
    }

    /**
     * F1Whisper: fail-safe abort after a requested trim could not be performed. Surfaces [messageRes]
     * to the user and restores the screen to [MediaState.FinishedRecording] so the recording (still
     * intact, with the chosen trim handles) can be replayed, re-trimmed, re-sent, or discarded. We
     * NEVER send the untrimmed original after a trim request - that would leak more audio than the
     * user intended to share. Mirrors MessageServiceImpl.showAudioTrimFailedAndAbort().
     */
    private suspend fun abortSendAfterTrimFailure(recordingFile: File, @StringRes messageRes: Int) {
        sendingAudio = false
        _state.value = _state.value.copy(
            mediaState = MediaState.FinishedRecording(file = recordingFile),
        )
        _events.send(VoiceRecorderViewModelEvent.TrimFailedSendAborted(messageRes))
    }

    fun discard(force: Boolean = false) {
        if (_transcriptMode.value != TranscriptMode.Voice || sendingAudio) return
        if (liveRecorder != null) {
            stopLiveRecording(keepTranscript = !force) { discard(force) }
            return
        }
        viewModelScope.launch {
            when (val currentMediaState = _state.value.mediaState) {
                is MediaState.Record -> {
                    stopRecording()
                    if (currentMediaState.duration >= discardConfirmationThresholdDuration && !force) {
                        _events.send(VoiceRecorderViewModelEvent.ConfirmationRequiredToDiscard)
                    } else {
                        _events.send(VoiceRecorderViewModelEvent.Discarded)
                    }
                }
                is MediaState.FinishedRecording -> {
                    val duration = getDurationFromFile(currentMediaState.file)
                    if (duration >= discardConfirmationThresholdDuration && !force) {
                        _events.send(VoiceRecorderViewModelEvent.ConfirmationRequiredToDiscard)
                    } else {
                        _events.send(VoiceRecorderViewModelEvent.Discarded)
                    }
                }
                is MediaState.Playback -> {
                    releaseMediaPlayer()
                    _events.send(VoiceRecorderViewModelEvent.Discarded)
                }
            }
        }
    }

    fun onLostAudioFocus() {
        when (val currentMediaState = _state.value.mediaState) {
            is MediaState.Record -> {
                stopRecording()
            }
            is MediaState.FinishedRecording -> {
                // Do nothing
            }
            is MediaState.Playback -> {
                releaseMediaPlayer()
                _state.value = _state.value.copy(
                    mediaState = currentMediaState.copy(isPlaying = false),
                )
            }
        }
    }

    private fun getDurationFromFile(file: File): Duration {
        logger.info("Attempting to retrieve duration from file {}", file)
        if (!file.exists()) {
            logger.error("File was not found")
            return Duration.ZERO
        }
        val durationCheckMediaPlayer: MediaPlayer = try {
            MediaPlayer.create(appContext, file.toUri())
                ?: run {
                    logger.warn("Unable to create a media player for checking size")
                    return Duration.ZERO
                }
        } catch (e: IllegalStateException) {
            logger.error("Failed to create media player to check duration", e)
            return Duration.ZERO
        }

        val durationMs = durationCheckMediaPlayer.duration
        durationCheckMediaPlayer.release()
        logger.info("Duration in ms {}", durationMs)
        return if (durationMs > 0) {
            durationMs.milliseconds
        } else {
            Duration.ZERO
        }
    }

    @Throws(IOException::class)
    private fun createAudioOutputFile(): File =
        fileService.createTempFile(prefix = "voice", suffix = VOICE_MESSAGE_FILE_EXTENSION)

    /**
     *  Safe to call for an already released and cleared local media recorder
     */
    private fun releaseMediaRecorder() {
        mediaRecorder?.let { recorder ->
            logger.info("Releasing media recorder {}", recorder)
            runCatching {
                recorder.reset()
                recorder.release()
                mediaRecorder = null
                logger.info("Released media recorder {}", recorder)
            }
        }
    }

    /**
     *  Safe to call for an already released and cleared local media player
     */
    private fun releaseMediaPlayer() {
        mediaPlayer?.let { player ->
            runCatching {
                logger.info("Releasing media player {}", player)
                player.reset()
                player.release()
                mediaPlayer = null
                logger.info("Released media player {}", player)
            }
        }
    }

    fun onScoStateChanged(scoAudioState: Int) {
        val voiceRecorderBluetoothDisableSetting: Boolean? = when (scoAudioState) {
            AudioManager.SCO_AUDIO_STATE_CONNECTED -> false
            AudioManager.SCO_AUDIO_STATE_DISCONNECTED -> true
            AudioManager.SCO_AUDIO_STATE_ERROR -> false
            else -> null
        }
        voiceRecorderBluetoothDisableSetting?.let { setting ->
            preferenceService.setVoiceRecorderBluetoothDisabled(setting)
        }
        _state.value = _state.value.copy(
            scoAudioState = scoAudioState,
        )
        logger.info(
            "SCO audio state: {}",
            when (scoAudioState) {
                AudioManager.SCO_AUDIO_STATE_CONNECTED -> "connected"
                AudioManager.SCO_AUDIO_STATE_DISCONNECTED -> "disconnected"
                AudioManager.SCO_AUDIO_STATE_CONNECTING -> "connecting"
                AudioManager.SCO_AUDIO_STATE_ERROR -> "error"
                else -> ""
            },
        )
    }

    override fun onCleared() {
        liveRecorder?.stop()
        cancelTranscript()
        releaseMediaRecorder()
        releaseMediaPlayer()
    }

    companion object {
        private val discardConfirmationThresholdDuration = 10.seconds

        // F1Whisper: sentinel for "no explicit trim end set" -> crop until the end of the recording.
        const val TRIM_END_UNSET = -1L
    }
}
