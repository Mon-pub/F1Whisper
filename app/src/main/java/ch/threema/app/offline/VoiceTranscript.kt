package ch.threema.app.offline

import android.content.Context
import android.view.View
import android.view.ViewStub
import androidx.appcompat.app.AlertDialog
import androidx.core.text.BidiFormatter
import androidx.core.view.isVisible
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import ch.threema.app.R
import ch.threema.app.eventbus.GlobalEventFlows
import ch.threema.app.eventbus.events.MessageEvent
import ch.threema.app.messagereceiver.MessageReceiver
import ch.threema.app.services.DisappearingMessageService
import ch.threema.app.services.FileService
import ch.threema.app.services.MessageService
import ch.threema.app.ui.listitemholder.ComposeMessageHolder
import ch.threema.app.usecases.CopyToClipboardUseCase
import ch.threema.app.utils.FileUtil
import ch.threema.app.utils.MimeUtil
import ch.threema.base.ProgressListener
import ch.threema.base.utils.getThreemaLogger
import ch.threema.storage.models.AbstractMessageModel
import ch.threema.storage.models.DistributionListMessageModel
import ch.threema.storage.models.MessageModel
import ch.threema.storage.models.MessageState
import ch.threema.storage.models.MessageType
import ch.threema.storage.models.group.GroupMessageModel
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.NumberFormat
import java.util.Locale
import java.util.WeakHashMap
import java.util.function.Consumer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.get

/** One per conversation adapter. Neither a player refresh nor a recycled row owns the work. */
class VoiceTranscript(
    private val receiver: MessageReceiver<*>,
    private val messages: MessageService,
    private val files: FileService,
    private val prepareFileDownload: Consumer<Runnable>,
) : KoinComponent {
    private val rows = WeakHashMap<ComposeMessageHolder, String>()
    private val sessions = mutableMapOf<String, Session>()

    fun bind(holder: ComposeMessageHolder, message: AbstractMessageModel) {
        // Expiry hides the whole content block. Restore it only for a live replacement.
        if (!holder.contentView.isVisible && !message.isDeleted && !DisappearingMessageService.isExpired(message)) {
            holder.contentView.isVisible = true
        }
        val previousUid = rows[holder]
        // A rebind may be the first observation of a newly started disappearing timer.
        val uid = message.uid?.takeIf {
            sessions[it]?.watch(message) ?: (isEligible(message) && receiver.isMessageBelongsToMe(message))
        }
        // Ordinary files need no transcript views unless recycling a previously bound audio row.
        if (uid == null && previousUid == null) return
        val button = holder.contentView.findViewById<VoiceTranscriptButton>(R.id.voice_transcribe)
        val transcript = holder.contentView.findViewById<VoiceTranscriptView>(R.id.voice_transcript)
            ?: holder.contentView.findViewById<ViewStub>(R.id.voice_transcript_stub).inflate() as VoiceTranscriptView
        val sameMessage = uid != null && previousUid == uid
        if (!sameMessage) {
            button.cancelPendingInputEvents()
            transcript.label.cancelPendingInputEvents()
            transcript.copy.cancelPendingInputEvents()
        }
        button.isVisible = uid != null
        if (uid == null) {
            rows.remove(holder)
            button.setOnClickListener(null)
            transcript.label.setOnClickListener(null)
            transcript.copy.setOnClickListener(null)
            render(holder, null)
            return
        }
        val colors = holder.bodyTextView.textColors
        button.imageTintList = colors
        transcript.body.setTextColor(colors)
        transcript.label.setTextColor(colors)
        transcript.label.compoundDrawableTintList = colors
        transcript.copy.imageTintList = colors
        rows[holder] = uid
        // Do not use ChatAdapterDecorator.setOnClickListener: it relays DOWN to the swipe
        // recognizer and forwards clicks and long presses to message selection.
        button.setOnClickListener { view ->
            val owner = view.findViewTreeLifecycleOwner() ?: return@setOnClickListener
            fun stillBound() = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
                rows[holder] == uid &&
                isEligible(message) &&
                message.uid == uid
            if (!stillBound()) return@setOnClickListener
            val session = sessions[uid]
            if (session == null) {
                val open = Runnable {
                    if (!stillBound() || uid in sessions) return@Runnable
                    val newSession = Session(owner, view.context, message, uid)
                    sessions[uid] = newSession
                    newSession.open()
                }
                if (!message.fileData.isDownloaded && !MimeUtil.isVoiceMessage(message.fileData)) {
                    prepareFileDownload.accept(open)
                } else {
                    open.run()
                }
            } else {
                session.expanded = !session.expanded
                refresh(uid)
            }
        }
        transcript.label.setOnClickListener {
            if (rows[holder] == uid) sessions[uid]?.chooseLanguage()
        }
        transcript.copy.setOnClickListener {
            if (rows[holder] == uid) sessions[uid]?.copyTranscript(holder)
        }
        render(holder, sessions[uid], sameMessage)
    }

    private fun refresh(uid: String) {
        for ((holder, boundUid) in rows) {
            if (boundUid == uid) render(holder, sessions[uid])
        }
    }

    private fun render(holder: ComposeMessageHolder, session: Session?, sameMessage: Boolean = true) {
        holder.contentView.findViewById<VoiceTranscriptView>(R.id.voice_transcript).render(
            action = holder.contentView.findViewById(R.id.voice_transcribe),
            open = session?.expanded == true,
            working = session?.busy == true,
            percent = session?.progress,
            status = session?.status.orEmpty(),
            text = session?.text.orEmpty(),
            canCopy = session?.canCopy == true,
            // Invalidation, lifecycle stop and holder reuse must blank synchronously, not fade.
            sameMessage = sameMessage && session != null,
        )
    }

    private inner class Session(
        val owner: LifecycleOwner,
        val context: Context,
        val message: AbstractMessageModel,
        val uid: String,
    ) : DefaultLifecycleObserver {
        var expanded = true
        var status = ""
        var text = ""
        var busy = false
        var progress: Int? = null
        private var disappearing = false
        val canCopy get() = expanded && !busy && !disappearing && text.isNotBlank()
        private var events: Job? = null
        private var expiry: Job? = null
        private var deadline = Long.MAX_VALUE
        private var attempt: Job? = null
        private var picker: AlertDialog? = null
        private var language: String? = null

        fun open() {
            owner.lifecycle.addObserver(this)
            if (!watch(message)) return
            events = owner.lifecycleScope.launch {
                get<GlobalEventFlows>().messages.collect { event ->
                    when (event) {
                        is MessageEvent.MessageRemovedLocally -> if (event.message.uid == uid) close()
                        is MessageEvent.MessageDeletedForAll -> if (event.message.uid == uid) close()
                        is MessageEvent.MessagesUpdated -> event.messages.firstOrNull { it.uid == uid }?.let(::watch)
                        else -> Unit
                    }
                }
            }
            start(null)
        }

        override fun onStop(owner: LifecycleOwner) = close(invalid = false)

        private fun close(invalid: Boolean = true) {
            if (sessions[uid] !== this) return
            sessions.remove(uid)
            owner.lifecycle.removeObserver(this)
            events?.cancel()
            expiry?.cancel()
            attempt?.cancel()
            picker?.dismiss()
            refresh(uid)
            if (invalid) {
                rows.entries.removeAll { (holder, boundUid) ->
                    if (boundUid != uid) return@removeAll false
                    holder.contentView.findViewById<View>(R.id.voice_transcribe).isVisible = false
                    true
                }
            }
        }

        fun watch(current: AbstractMessageModel?): Boolean {
            if (current == null ||
                current.uid != uid ||
                !isEligible(current) ||
                !receiver.isMessageBelongsToMe(current) ||
                deadline <= System.currentTimeMillis()
            ) {
                close()
                return false
            }
            if (!disappearing && (current.isDisappearing || current.expireStartedAt != null)) {
                disappearing = true
                refresh(uid)
            }
            // A stale pre-download snapshot must not extend an already observed deadline.
            val started = current.expireStartedAt ?: return true
            val end = current.expiresAt
                ?: current.disappearingTimerSeconds?.takeIf { it > 0 }?.let { started + it * 1000L }
                ?: return true
            if (end < deadline) {
                deadline = end
                expiry?.cancel()
                expiry = owner.lifecycleScope.launch {
                    delay(end - System.currentTimeMillis())
                    close()
                }
            }
            return sessions[uid] === this
        }

        private fun languageName(code: String): String =
            Locale.forLanguageTag(code).getDisplayName(context.resources.configuration.locales[0]).ifBlank { code }

        // The conversation blocks descendant focus and owns long presses for message selection.
        // Use an explicit copy affordance rather than starting TextView's competing selection mode.
        fun copyTranscript(holder: ComposeMessageHolder) {
            if (!canCopy) return
            val source = attempt
            owner.lifecycleScope.launch {
                currentMessage() ?: return@launch
                if (sessions[uid] === this@Session && rows[holder] == uid && attempt === source && canCopy) {
                    get<CopyToClipboardUseCase>().call(text)
                }
            }
        }

        fun chooseLanguage() {
            if (!expanded || picker?.isShowing == true || !watch(message)) return
            val languages = OfflinePacks.supportedSpeechLanguages(context).associateWith(::languageName).entries.sortedBy { it.value }
            val labels = listOf(context.getString(R.string.voice_transcript_auto)) + languages.map { it.value }
            picker = MaterialAlertDialogBuilder(context)
                .setTitle(R.string.voice_transcript_title)
                .setSingleChoiceItems(labels.toTypedArray(), languages.indexOfFirst { it.key == language } + 1) { dialog, index ->
                    dialog.dismiss()
                    start(languages.getOrNull(index - 1)?.key)
                }
                .setPositiveButton(R.string.retry) { _, _ -> start(language) }
                .setNegativeButton(R.string.close, null)
                .show()
        }

        private suspend fun currentMessage(): AbstractMessageModel? = withContext(Dispatchers.IO) {
            when (message) {
                is MessageModel -> messages.getContactMessageModel(uid)
                is GroupMessageModel -> messages.getGroupMessageModel(uid)
                is DistributionListMessageModel -> messages.getDistributionListMessageModel(message.id.toLong())
                else -> null
            }
        }.takeIf(::watch)

        private fun start(selected: String?) {
            if (sessions[uid] !== this) return
            val previous = attempt
            language = selected
            text = ""
            busy = true
            progress = null
            val initial = context.getString(if (selected == null) R.string.offline_detecting else R.string.voice_transcript_running)
            status = initial
            refresh(uid)
            attempt = owner.lifecycleScope.launch {
                previous?.cancelAndJoin()
                try {
                    // The bubble can be a detached, stale snapshot. Re-read before accessing media.
                    var current = currentMessage() ?: return@launch
                    if (!current.fileData.isDownloaded) {
                        val downloading = context.getString(R.string.voice_transcript_downloading)
                        val locale = context.resources.configuration.locales[0]
                        val format = NumberFormat.getPercentInstance(locale)
                        status = downloading
                        refresh(uid)
                        val source = current
                        val downloaded = withContext(Dispatchers.IO) {
                            // Children of this download cannot outlive a retry or the switch to recognition.
                            messages.downloadMediaMessage(
                                source,
                                object : ProgressListener {
                                    override fun updateProgress(progress: Int) {
                                        launch(Dispatchers.Main.immediate) progressUpdate@{
                                            if (!watch(source)) return@progressUpdate
                                            this@Session.progress = progress.coerceIn(0, 100)
                                            val value = BidiFormatter.getInstance(locale).unicodeWrap(format.format(progress / 100.0))
                                            status = "$downloading $value"
                                            refresh(uid)
                                        }
                                    }

                                    override fun onFinished(success: Boolean) = Unit
                                },
                            )
                        }
                        current = currentMessage() ?: return@launch
                        check(downloaded || current.fileData.isDownloaded)
                        progress = null
                        status = initial
                        refresh(uid)
                    }
                    var resultLanguage = selected.orEmpty()
                    transcribe(
                        context,
                        current,
                        selected,
                        onStatus = {
                            ensureActive()
                            status = it
                            if (watch(current)) refresh(uid)
                        },
                        onUpdate = { result, code ->
                            ensureActive()
                            resultLanguage = code
                            text = result
                            if (watch(current)) refresh(uid)
                        },
                    )
                    status = when {
                        text.isBlank() -> context.getString(R.string.voice_transcript_failed)
                        selected != null -> languageName(selected)
                        else -> context.getString(
                            R.string.voice_transcript_detected,
                            BidiFormatter.getInstance(context.resources.configuration.locales[0]).unicodeWrap(languageName(resultLanguage)),
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    ensureActive()
                    status = (e as? OfflineLanguageException)?.message ?: context.getString(R.string.voice_transcript_failed)
                }
                busy = false
                progress = null
                if (watch(message)) refresh(uid)
            }
        }
    }

    private suspend fun transcribe(
        context: Context,
        message: AbstractMessageModel,
        language: String?,
        onStatus: (String) -> Unit,
        onUpdate: (String, String) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val uid = checkNotNull(message.uid)
        check(isEligible(message))
        // Own a private, unique file for the whole call, including cancellation during decryption.
        val file = files.createTempFile("voice-", null)
        try {
            val source = checkNotNull(files.decryptMessageFileToStream(uid))
            source.use { input ->
                file.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                }
            }
            withContext(Dispatchers.Main.immediate) {
                OfflineSpeech.transcribe(context, file, language, onStatus, onUpdate)
            }
        } finally {
            FileUtil.deleteFileOrWarn(file, "voice transcription", logger)
        }
    }

    companion object {
        private val logger = getThreemaLogger("VoiceTranscript")

        @JvmStatic
        fun isEligible(message: AbstractMessageModel): Boolean =
            !message.uid.isNullOrEmpty() &&
                !message.isDeleted &&
                message.type == MessageType.FILE &&
                message.state != MessageState.TRANSCODING &&
                !DisappearingMessageService.isExpired(message) &&
                message.fileData.run { !isListenOnce && MimeUtil.isTranscribableAudio(this) }
    }
}
