package ch.threema.app.voicemessage

import android.Manifest.permission
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothHeadset
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.PorterDuff
import android.media.AudioManager
import android.media.AudioManager.OnAudioFocusChangeListener
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.transition.ChangeBounds
import android.transition.Fade
import android.transition.TransitionManager
import android.transition.TransitionSet
import android.view.Choreographer
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.SeekBar.OnSeekBarChangeListener
import android.widget.TextView
import androidx.core.app.ActivityCompat
import androidx.core.content.getSystemService
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ch.threema.android.ToastDuration
import ch.threema.android.showToast
import ch.threema.app.R
import ch.threema.app.activities.ThreemaAppCompatActivity
import ch.threema.app.di.DIJavaCompat.isSessionScopeReady
import ch.threema.app.dialogs.GenericAlertDialog
import ch.threema.app.dialogs.GenericAlertDialog.DialogClickListener
import ch.threema.app.messagereceiver.MessageReceiver
import ch.threema.app.offline.LivePreview
import ch.threema.app.preference.service.PreferenceService
import ch.threema.app.services.ActivityService
import ch.threema.app.ui.AudioTrimView
import ch.threema.app.utils.ConfigUtils
import ch.threema.app.utils.IntentDataUtil
import ch.threema.app.utils.logScreenVisibility
import ch.threema.base.utils.getThreemaLogger
import ch.threema.common.toHMMSS
import ch.threema.common.toIntCapped
import com.google.android.material.button.MaterialButton
import kotlin.jvm.Throws
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.androidx.viewmodel.ext.android.viewModel
import org.koin.core.parameter.parametersOf

private val logger = getThreemaLogger("VoiceRecorderActivity")

class VoiceRecorderActivity : ThreemaAppCompatActivity(), OnAudioFocusChangeListener {

    init {
        logScreenVisibility(logger)
    }

    private val viewModel: VoiceRecorderViewModel by viewModel {
        parametersOf(
            requireMessageReceiverArgument(),
        )
    }

    private var wasRecreated = false

    private val preferenceService by inject<PreferenceService>()

    private lateinit var timerText: TextView
    private lateinit var sendButton: MaterialButton
    private lateinit var playButton: ImageView
    private lateinit var recordingPauseResumeButton: ImageView
    private lateinit var recordingOrPlayingIndicator: ImageView
    private lateinit var bluetoothToggle: ImageView
    private lateinit var listenOnceToggle: ImageView
    private lateinit var seekBar: SeekBar
    private lateinit var audioTrimView: AudioTrimView

    // F1Whisper: track whether the trim widget has loaded the current recording's waveform, so we
    // only kick off the (one-shot) waveform extraction once per finished recording.
    private var trimWaveformLoadedForUri: Uri? = null

    private var hasAudioFocus = false

    private var pulse: ObjectAnimator? = null
    private lateinit var micWaveform: MicWaveformView
    private var keepAliveJob: Job? = null

    private lateinit var audioManager: AudioManager

    private val audioStateChangedReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            viewModel.onScoStateChanged(
                scoAudioState = intent.getIntExtra(
                    /* name = */
                    AudioManager.EXTRA_SCO_AUDIO_STATE,
                    /* defaultValue = */
                    AudioManager.SCO_AUDIO_STATE_ERROR,
                ),
            )
        }
    }

    private val updateSeekbarCallback: Choreographer.FrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            viewModel.mediaPlayer?.let { mediaPlayer ->
                if (mediaPlayer.isPlaying) {
                    val currentProgress = mediaPlayer.currentPosition
                    seekBar.progress = currentProgress
                    timerText.text = currentProgress.milliseconds.toHMMSS()
                    // F1Whisper: drive the moving playback cursor on the trim timeline so it tracks
                    // the current preview position, mirroring the video trimmer's playhead
                    // (AudioTrimEditView.updatePlayhead). The widget only draws the cursor inside the
                    // selected trim window, so the absolute clip position is what we push here.
                    audioTrimView.setPlayheadPosition(currentProgress.toLong())
                }
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!isSessionScopeReady()) {
            finish()
            return
        }

        setContentView(R.layout.activity_voice_recorder)

        // keep screen on during recording
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        audioManager = getSystemService<AudioManager>()!!

        if (intent == null) {
            logger.error("Missing intent")
            finish()
            return
        }

        wasRecreated = savedInstanceState != null

        // F1Whisper: when the recorder was launched as a reply to a quoted message, forward the quoted
        // apiMessageId to the view model so the sent voice note carries the reply-quote (via "qi").
        viewModel.replyQuoteApiMessageId = IntentDataUtil.getQuotedApiMessageIdFromIntent(intent)

        // F1Whisper: do NOT prompt for BLUETOOTH_CONNECT (the "Nearby devices" permission) just to
        // record a voice message. It is only needed to route recording through a connected Bluetooth
        // headset (SCO); recording works fine with the built-in mic without it. Signal records voice
        // notes the same way - no BLUETOOTH_CONNECT request, no SCO. The Bluetooth toggle / SCO path
        // here is already gated on checkSelfPermission(BLUETOOTH_CONNECT) (see checkIsBluetoothEnabled
        // / hasBluetoothConnectPermission), so a user who has granted the permission manually still
        // gets the toggle; everyone else just records on the phone mic with no annoying prompt.
        postPermissionOnCreate(wasRecreated = wasRecreated)
    }

    @Throws(IllegalStateException::class)
    private fun requireMessageReceiverArgument(): MessageReceiver<*> {
        val messageReceiver = IntentDataUtil.getMessageReceiverFromIntent(this, intent)
        check(messageReceiver != null) {
            "Missing message receiver"
        }
        return messageReceiver
    }

    private fun postPermissionOnCreate(wasRecreated: Boolean) {
        timerText = findViewById(R.id.timer_text)
        micWaveform = findViewById(R.id.mic_waveform)
        micWaveform.level = { viewModel.micLevel }
        setupTranscript()

        sendButton = findViewById(R.id.send_button)
        sendButton.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            viewModel.send()
        }

        findViewById<ImageView>(R.id.discard_button).setOnClickListener {
            viewModel.discard()
        }

        playButton = findViewById(R.id.play_button)

        recordingPauseResumeButton = findViewById(R.id.recording_pause_resume_button)

        listenOnceToggle = findViewById(R.id.listen_once_toggle)
        listenOnceToggle.setOnClickListener {
            viewModel.toggleListenOnce()
        }

        seekBar = findViewById(R.id.seekbar)
        seekBar.setOnSeekBarChangeListener(
            object : OnSeekBarChangeListener {

                private var seekingTo: Int = -1

                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        seekingTo = progress
                        timerText.text = progress.milliseconds.toHMMSS()
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) {
                    viewModel.pausePlayback()
                }

                override fun onStopTrackingTouch(seekBar: SeekBar) {
                    if (seekingTo >= 0) {
                        viewModel.seekPlaybackTo(seekingTo.milliseconds)
                        viewModel.resumePlayback()
                    }
                }
            },
        )

        recordingOrPlayingIndicator = findViewById(R.id.recording_or_playing_indicator)

        // F1Whisper: dual-handle waveform trim widget. The chosen window is forwarded to the view
        // model, which losslessly crops the clip on send.
        audioTrimView = findViewById(R.id.audio_trim_view)
        audioTrimView.setOnTrimChangedListener { startMs, endMs ->
            viewModel.setTrimWindow(startMs, endMs)
        }

        val isBluetoothEnabled: Boolean = checkIsBluetoothEnabled()
        bluetoothToggle = findViewById(R.id.bluetooth_toggle)
        bluetoothToggle.isVisible = isBluetoothEnabled
        if (isBluetoothEnabled) {
            bluetoothToggle.setOnClickListener {
                onClickBluetoothToggle()
            }
            registerReceiver(
                /* receiver = */
                audioStateChangedReceiver,
                /* filter = */
                IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED),
            )
        }

        lifecycleScope.launch {
            repeatOnLifecycle(state = Lifecycle.State.STARTED) {
                launch {
                    viewModel.events.collect(::onViewModelEvent)
                }
                launch {
                    viewModel.state.collect(::onStateChanged)
                }
            }
        }

        if (!wasRecreated) {
            if (isBluetoothEnabled && !preferenceService.getVoiceRecorderBluetoothDisabled()) {
                tryStartBluetoothScoConnection()
            }
            requestAudioFocus()
            viewModel.startRecording()
        }
    }

    private fun setupTranscript() {
        val root = findViewById<ViewGroup>(R.id.parent_layout)
        val sheet = findViewById<ViewGroup>(R.id.bottom_sheet)
        val controls = findViewById<View>(R.id.recorder_controls)
        val panel = findViewById<View>(R.id.transcript_panel)
        val status = findViewById<TextView>(R.id.transcript_status)
        val progress = findViewById<View>(R.id.transcript_progress)
        val symbol = findViewById<View>(R.id.transcript_symbol)
        val words = findViewById<RecorderTranscriptView>(R.id.live_transcript)
        val editor = findViewById<EditText>(R.id.transcript_editor)
        val edit = findViewById<MaterialButton>(R.id.edit_transcript)
        val send = findViewById<MaterialButton>(R.id.send_as_text)
        val actions = findViewById<View>(R.id.transcript_actions)
        val keyboard = WindowInsetsControllerCompat(window, editor)
        send.icon = send.icon?.mutate()?.apply { isAutoMirrored = true }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime(),
            )
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val available = root.height - root.paddingTop - root.paddingBottom
            val lines = ((available - (124 * resources.displayMetrics.density)) / editor.lineHeight).toInt().coerceIn(1, 6)
            if (editor.maxLines != lines) {
                editor.minLines = minOf(2, lines)
                editor.maxLines = lines
            }
        }
        sheet.doOnPreDraw {
            sheet.translationY = sheet.height * 0.6f
            sheet.alpha = 0f
            sheet.animate().translationY(0f).alpha(1f).setDuration(280).setInterpolator(DecelerateInterpolator(2f)).start()
        }
        editor.doAfterTextChanged {
            if (viewModel.transcriptMode.value == TranscriptMode.Editing) {
                viewModel.textDraft = it.toString()
                send.isEnabled = !it.isNullOrBlank()
                send.alpha = if (send.isEnabled) 1f else 0.5f
            }
        }
        edit.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (viewModel.transcriptMode.value == TranscriptMode.Voice) {
                viewModel.useTranscript(sendNow = false)
            } else {
                viewModel.cancelTextEdit()
            }
        }
        send.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (viewModel.transcriptMode.value == TranscriptMode.Editing) {
                viewModel.sendEditedText()
            } else {
                viewModel.useTranscript(sendNow = true)
            }
        }
        var previous: LivePreview? = null
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(viewModel.livePreview, viewModel.transcriptMode, viewModel.state) { preview, mode, state ->
                    (if (state.listenOnce) null else preview) to mode
                }.collect { (preview, mode) ->
                    val editing = mode == TranscriptMode.Editing
                    val busy = mode == TranscriptMode.Preparing || mode == TranscriptMode.Sending
                    val hasText = preview is LivePreview.Words && (preview.committed.isNotBlank() || preview.partial.isNotBlank())
                    val showActions = hasText || mode != TranscriptMode.Voice
                    if (sheet.isLaidOut &&
                        (editing != editor.isVisible || panel.isVisible != (preview != null) || actions.isVisible != showActions)
                    ) {
                        val transition = TransitionSet().apply {
                            addTransition(ChangeBounds().setDuration(230))
                            addTransition(Fade().setDuration(150))
                            interpolator = DecelerateInterpolator(1.6f)
                        }
                        TransitionManager.beginDelayedTransition(root, transition)
                    }
                    panel.isVisible = preview != null
                    controls.isVisible = mode == TranscriptMode.Voice
                    status.text = when {
                        mode == TranscriptMode.Sending -> getString(R.string.state_sending)
                        editing -> getString(R.string.voice_transcript_title)
                        preview is LivePreview.Status -> preview.text
                        preview is LivePreview.Detecting -> getString(R.string.offline_detecting)
                        preview is LivePreview.Unavailable -> getString(R.string.live_transcript_unavailable)
                        busy -> getString(R.string.voice_transcript_running)
                        hasText -> getString(R.string.voice_transcript_title)
                        else -> getString(R.string.live_transcript_listening)
                    }
                    progress.isVisible = busy || preview is LivePreview.Detecting
                    symbol.isVisible = !progress.isVisible
                    actions.isVisible = showActions
                    edit.isVisible = mode != TranscriptMode.Sending
                    val cancel = mode != TranscriptMode.Voice
                    if (edit.isActivated != cancel) {
                        edit.isActivated = cancel
                        edit.setIconResource(if (cancel) R.drawable.ic_close else R.drawable.ic_edit)
                        edit.setText(if (cancel) R.string.cancel else R.string.edit)
                    }
                    words.isVisible = hasText && mode != TranscriptMode.Sending && !editing
                    if (preview is LivePreview.Words && words.isVisible && preview != previous) {
                        words.render(preview)
                        previous = preview
                    }
                    send.isVisible = !busy
                    send.isEnabled = !editing || viewModel.textDraft.isNotBlank()
                    send.alpha = if (send.isEnabled) 1f else 0.5f
                    if (editing && !editor.isVisible) {
                        editor.isVisible = true
                        editor.setText(viewModel.textDraft)
                        editor.setSelection(editor.length())
                        editor.requestFocus()
                        editor.post { if (editor.isShown) keyboard.show(WindowInsetsCompat.Type.ime()) }
                    } else if (!editing && editor.isVisible) {
                        keyboard.hide(WindowInsetsCompat.Type.ime())
                        editor.clearFocus()
                        editor.isVisible = false
                        editor.text.clear()
                    }
                }
            }
        }
    }

    private fun onViewModelEvent(event: VoiceRecorderViewModelEvent) {
        when (event) {
            is VoiceRecorderViewModelEvent.FailedToCreateAudioOutputFile -> {
                showToast(R.string.recording_canceled, ToastDuration.LONG)
                finish()
            }
            VoiceRecorderViewModelEvent.FailedToOpenAudioRecorder -> {
                showToast(R.string.recording_canceled, ToastDuration.LONG)
                finish()
            }
            VoiceRecorderViewModelEvent.FailedToPlayRecording -> {
                showToast(R.string.an_error_occurred)
            }
            VoiceRecorderViewModelEvent.RecorderReachedMaxDuration -> {
                showSendConfirmationDialog()
            }
            VoiceRecorderViewModelEvent.RecorderReachedMaxFileSize -> {
                showSendConfirmationDialog()
            }
            VoiceRecorderViewModelEvent.RecorderError -> {
                showToast(R.string.recording_canceled, ToastDuration.LONG)
                viewModel.stopRecording()
                finish()
            }
            is VoiceRecorderViewModelEvent.PlaybackFinished -> {
                seekBar.progress = event.endProgress
                // F1Whisper: playback ended -> hide the moving playback cursor on the trim timeline.
                audioTrimView.clearPlayhead()
            }
            VoiceRecorderViewModelEvent.Sent -> {
                finish()
            }
            VoiceRecorderViewModelEvent.TextSendFailed -> showToast(R.string.voice_text_send_failed, ToastDuration.LONG)
            VoiceRecorderViewModelEvent.FailedToDetermineDuration -> {
                showToast(R.string.unable_to_determine_recording_length, ToastDuration.LONG)
            }
            is VoiceRecorderViewModelEvent.TrimFailedSendAborted -> {
                // F1Whisper fail-safe: the user asked to trim, the crop could not be performed, so
                // NOTHING was sent. Surface a clear error and keep the recorder open so the user can
                // retry, remove the trim, or discard - we never silently send the untrimmed original.
                showToast(event.messageRes, ToastDuration.LONG)
            }
            VoiceRecorderViewModelEvent.ConfirmationRequiredToDiscard -> {
                showDiscardConfirmationDialog()
            }
            VoiceRecorderViewModelEvent.Discarded -> {
                finish()
            }
        }
    }

    private val onClickPauseRecording = View.OnClickListener {
        viewModel.pauseRecording()
    }

    private val onClickResumeRecording = View.OnClickListener {
        viewModel.resumeRecording()
    }

    private val onClickStopRecording = View.OnClickListener {
        viewModel.stopRecording()
    }

    private val onClickPlay = View.OnClickListener {
        if (viewModel.mediaPlayer != null) {
            viewModel.resumePlayback()
        } else {
            viewModel.startPlayback()
        }
    }

    private val onClickPausePlayback = View.OnClickListener {
        viewModel.pausePlayback()
    }

    @SuppressLint("SetTextI18n")
    private fun onStateChanged(screenState: VoiceRecorderScreenState) {
        logger.debug("State changed to {}", screenState)

        val mediaState = screenState.mediaState

        // Button to pause or resume the recording
        recordingPauseResumeButton.isVisible = mediaState is MediaState.Record
        if (mediaState is MediaState.Record) {
            if (mediaState.isRecording) {
                recordingPauseResumeButton.clearColorFilter()
            } else {
                recordingPauseResumeButton.setColorFilter(
                    getColor(R.color.material_red),
                    PorterDuff.Mode.SRC_IN,
                )
            }
            recordingPauseResumeButton.setImageResource(
                if (mediaState.isRecording) R.drawable.ic_pause else R.drawable.ic_record,
            )
            recordingPauseResumeButton.setContentDescription(
                getString(if (mediaState.isRecording) R.string.pause else R.string.continue_recording),
            )

            if (mediaState.isRecording) {
                recordingPauseResumeButton.setOnClickListener(onClickPauseRecording)
            } else {
                recordingPauseResumeButton.setOnClickListener(onClickResumeRecording)
            }
        }

        // The blinking indicator that blinks while recording or playback is active
        if (mediaState is MediaState.Playback) {
            recordingOrPlayingIndicator.setColorFilter(
                ConfigUtils.getColorFromAttribute(this, R.attr.colorOnSurface),
                PorterDuff.Mode.SRC_IN,
            )
            recordingOrPlayingIndicator.setImageResource(R.drawable.ic_play)
        } else {
            recordingOrPlayingIndicator.clearColorFilter()
            recordingOrPlayingIndicator.setImageResource(R.drawable.ic_record)
        }

        // Button to cancel the recording, start, pause or resume the playback
        playButton.setImageResource(
            when (mediaState) {
                is MediaState.Record -> R.drawable.ic_stop
                is MediaState.FinishedRecording -> R.drawable.ic_play
                is MediaState.Playback -> if (mediaState.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
            },
        )
        playButton.contentDescription = getString(
            when (mediaState) {
                is MediaState.Record -> R.string.stop
                is MediaState.FinishedRecording -> R.string.play
                is MediaState.Playback -> if (mediaState.isPlaying) R.string.pause else R.string.play
            },
        )
        playButton.setOnClickListener(
            when (mediaState) {
                is MediaState.Record -> onClickStopRecording
                is MediaState.FinishedRecording -> onClickPlay
                is MediaState.Playback -> if (mediaState.isPlaying) onClickPausePlayback else onClickPlay
            },
        )

        // F1Whisper: dual-handle trim widget. Visible once recording is finished (and during
        // playback), hidden while recording. The waveform is loaded once per finished recording.
        val recordingUri: Uri? = when (mediaState) {
            is MediaState.FinishedRecording -> mediaState.file.toUri()
            is MediaState.Playback -> mediaState.file.toUri()
            is MediaState.Record -> null
        }
        if (recordingUri != null) {
            audioTrimView.isVisible = true
            if (trimWaveformLoadedForUri != recordingUri) {
                trimWaveformLoadedForUri = recordingUri
                audioTrimView.load(recordingUri)
                // Announce how to use the trim handles for accessibility the first time it appears.
                audioTrimView.announceForAccessibility(getString(R.string.audio_trim_hint))
            }
        } else {
            audioTrimView.isVisible = false
        }

        // Seekbar while playback
        seekBar.isVisible = mediaState is MediaState.Playback
        if (mediaState is MediaState.Playback) {
            if (mediaState.duration.inWholeMilliseconds.toIntCapped() != seekBar.max) {
                seekBar.max = mediaState.duration.inWholeMilliseconds.toIntCapped()
            }
            if (mediaState.isPlaying) {
                Choreographer.getInstance().postFrameCallback(updateSeekbarCallback)
            } else {
                Choreographer.getInstance().removeFrameCallback(updateSeekbarCallback)
                // F1Whisper: paused -> hide the moving playback cursor (the trim handles stay).
                audioTrimView.clearPlayhead()
            }
        } else {
            // F1Whisper: not in playback (recording / finished) -> stop driving and hide the cursor.
            Choreographer.getInstance().removeFrameCallback(updateSeekbarCallback)
            audioTrimView.clearPlayhead()
        }

        setInhibitAppLock(
            mediaState is MediaState.Record || mediaState is MediaState.Playback && mediaState.isPlaying,
        )

        val currentlyRecording = mediaState is MediaState.Record && mediaState.isRecording
        val currentlyPlaying = mediaState is MediaState.Playback && mediaState.isPlaying
        micWaveform.recording = currentlyRecording && viewModel.livePreview.value != null
        micWaveform.isInvisible = mediaState !is MediaState.Record
        if (currentlyRecording || currentlyPlaying) {
            startBlinking()
        } else {
            stopBlinking()
            recordingOrPlayingIndicator.isInvisible = true
        }

        when (mediaState) {
            is MediaState.Record -> timerText.text = mediaState.duration.toHMMSS()
            is MediaState.FinishedRecording -> Unit
            is MediaState.Playback -> {}
        }

        bluetoothToggle.setImageResource(
            when (screenState.scoAudioState) {
                AudioManager.SCO_AUDIO_STATE_CONNECTED -> R.drawable.ic_bluetooth_connected
                AudioManager.SCO_AUDIO_STATE_DISCONNECTED, AudioManager.SCO_AUDIO_STATE_ERROR -> R.drawable.ic_bluetooth_disabled
                AudioManager.SCO_AUDIO_STATE_CONNECTING -> R.drawable.ic_bluetooth_searching_outline
                else -> R.drawable.ic_bluetooth_searching_outline
            },
        )

        // F1Whisper: reflect the "listen once" toggle state. When ACTIVE the toggle becomes a solid
        // primary-colored filled circle with a contrasting "1" (colorOnPrimary), an unmistakable
        // highlighted-chip look; when inactive it is the plain borderless button with a colorOnSurface
        // "1". The previous active state only swapped the tint (primary vs onSurface), which was barely
        // distinguishable on most themes.
        if (screenState.listenOnce) {
            listenOnceToggle.setBackgroundResource(R.drawable.bg_listen_once_active)
            listenOnceToggle.backgroundTintList = ColorStateList.valueOf(
                ConfigUtils.getColorFromAttribute(this, R.attr.colorPrimary),
            )
            listenOnceToggle.setColorFilter(
                ConfigUtils.getColorFromAttribute(this, R.attr.colorOnPrimary),
                PorterDuff.Mode.SRC_IN,
            )
        } else {
            listenOnceToggle.setBackgroundResource(R.drawable.selector_compose_button)
            listenOnceToggle.backgroundTintList = null
            listenOnceToggle.setColorFilter(
                ConfigUtils.getColorFromAttribute(this, R.attr.colorOnSurface),
                PorterDuff.Mode.SRC_IN,
            )
        }
        listenOnceToggle.contentDescription = getString(
            if (screenState.listenOnce) R.string.listen_once_enabled else R.string.listen_once_disabled,
        )
    }

    private fun showSendConfirmationDialog() {
        GenericAlertDialog.newInstance(
            /* title = */
            R.string.recording_stopped_title,
            /* message = */
            R.string.recording_stopped_message,
            /* positive = */
            R.string.yes,
            /* negative = */
            R.string.no,
            /* cancelable = */
            false,
        ).apply {
            setCallback(
                object : DialogClickListener {
                    override fun onYes(tag: String?, data: Any?) {
                        viewModel.send()
                    }

                    override fun onNo(tag: String?, data: Any?) {
                        viewModel.stopRecording()
                        finish()
                    }
                },
            )
        }.show(supportFragmentManager)
    }

    private fun showDiscardConfirmationDialog() {
        GenericAlertDialog.newInstance(
            /* title = */
            R.string.cancel_recording,
            /* message = */
            R.string.cancel_recording_message,
            /* positive = */
            R.string.yes,
            /* negative = */
            R.string.no,
            /* cancelable = */
            false,
        ).apply {
            setCallback { _, _ ->
                viewModel.discard(force = true)
            }
        }.show(supportFragmentManager)
    }

    private fun onClickBluetoothToggle() {
        val isBluetoothScoOn = try {
            audioManager.isBluetoothScoOn()
        } catch (e: Exception) {
            logger.error("Failed to determine current bluetooth sco state", e)
            return
        }
        if (isBluetoothScoOn) {
            tryStopBluetoothScoConnection()
        } else {
            tryStartBluetoothScoConnection()
        }
    }

    private fun checkIsBluetoothEnabled(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ActivityCompat.checkSelfPermission(this, permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }

        val bluetoothAdapter = BluetoothAdapter.getDefaultAdapter()
        val result = bluetoothAdapter != null &&
            bluetoothAdapter.isEnabled &&
            bluetoothAdapter.getProfileConnectionState(BluetoothHeadset.HEADSET) == BluetoothAdapter.STATE_CONNECTED

        logger.debug("isBluetoothEnabled = {}", result)
        return result
    }

    private fun startBlinking() {
        if (pulse != null) return
        recordingOrPlayingIndicator.isVisible = true
        pulse = ObjectAnimator.ofFloat(recordingOrPlayingIndicator, View.ALPHA, 1f, 0.35f).apply {
            duration = 640
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            start()
        }
    }

    private fun stopBlinking() {
        pulse?.cancel()
        pulse = null
        recordingOrPlayingIndicator.alpha = 1f
    }

    override fun enableOnBackPressedCallback() = true

    override fun handleOnBackPressed() {
        if (viewModel.transcriptMode.value == TranscriptMode.Voice) {
            showDiscardConfirmationDialog()
        } else {
            viewModel.cancelTextEdit()
        }
    }

    private fun requestAudioFocus() {
        logger.debug("requestAudioFocus")
        if (hasAudioFocus) {
            return
        }
        audioManager.requestAudioFocus(
            this,
            AudioManager.STREAM_MUSIC,
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE,
        )
        hasAudioFocus = true
    }

    private fun abandonAudioFocus() {
        logger.debug("abandonAudioFocus")
        getSystemService<AudioManager>()?.abandonAudioFocus(this)
        hasAudioFocus = false
    }

    /**
     * Keep timed app-lock from activating by simulating activity
     *
     * @param shouldInhibit true if timed app-lock should be deactivated, false otherwise
     */
    private fun setInhibitAppLock(shouldInhibit: Boolean) {
        if (shouldInhibit && keepAliveJob?.isActive != true) {
            logger.info("Start inhibiting timed app-lock")
            keepAliveJob = lifecycleScope.launch {
                while (isActive) {
                    ActivityService.activityUserInteract(this@VoiceRecorderActivity)
                    delay(20.seconds)
                }
            }
        } else if (!shouldInhibit) {
            logger.info("Stop inhibiting timed app-lock")
            keepAliveJob?.cancel()
            keepAliveJob = null
        }
    }

    private fun tryStartBluetoothScoConnection() {
        logger.info("Starting bluetooth sco connection")
        try {
            audioManager.startBluetoothSco()
        } catch (e: Exception) {
            logger.error("Failed to start bluetooth sco connection", e)
        }
    }

    private fun tryStopBluetoothScoConnection() {
        logger.info("Stopping bluetooth sco connection")
        try {
            audioManager.stopBluetoothSco()
        } catch (e: Exception) {
            logger.error("Failed to stop bluetooth sco connection", e)
        }
    }

    override fun onAudioFocusChange(focusChange: Int) {
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
            // Lost focus for an unbounded amount of time: stop playback and release media player
            hasAudioFocus = false
            viewModel.onLostAudioFocus()
        }
    }

    override fun onPause() {
        super.onPause()
        logger.debug("onPause - isChangingConfigurations: {}", isChangingConfigurations)
        if (!isChangingConfigurations) {
            viewModel.onPause()
        }
    }

    override fun onDestroy() {
        pulse?.cancel()
        logger.debug("onDestroy - isChangingConfigurations: {}", isChangingConfigurations)
        Choreographer.getInstance().removeFrameCallback(updateSeekbarCallback)
        if (::audioTrimView.isInitialized) audioTrimView.clearPlayhead()
        if (checkIsBluetoothEnabled()) {
            // Keep bluetooth sco connection and audio focus during an activity recreate
            if (!isChangingConfigurations) {
                tryStopBluetoothScoConnection()
                abandonAudioFocus()
            }
            runCatching {
                unregisterReceiver(audioStateChangedReceiver)
            }
        }
        super.onDestroy()
    }

    override fun finish() {
        super.finish()
        overridePendingTransition(R.anim.fast_fade_in, R.anim.fast_fade_out)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_REQUEST_CODE_BLUETOOTH_CONNECT) {
            postPermissionOnCreate(wasRecreated = wasRecreated)
        }
    }

    companion object {

        const val VOICE_MESSAGE_FILE_EXTENSION = ".aac"

        private const val PERMISSION_REQUEST_CODE_BLUETOOTH_CONNECT = 45454
    }
}
