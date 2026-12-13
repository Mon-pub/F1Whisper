package ch.threema.app.offline

import android.util.LruCache
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.Player
import ch.threema.app.R
import ch.threema.app.offline.CaptionTiming.Companion.OVERLAP_MS
import ch.threema.app.offline.CaptionTiming.Companion.WINDOW_MS
import ch.threema.app.ui.InsetSides
import ch.threema.app.ui.SpacingValues
import ch.threema.app.ui.applyDeviceInsetsAsMargin
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One decrypted video, owned by its player view. Only the small cache of timed text survives seeks. */
class VideoCaptions(
    owner: LifecycleOwner,
    root: View,
    private val player: Player,
    private val file: File,
) : Player.Listener {
    private val scope = owner.lifecycleScope
    private val button = root.findViewById<ImageButton>(R.id.offline_captions_button)
    private val overlay = root.findViewById<TextView>(R.id.offline_captions_text)
    private val context = root.context
    private var dialog: AlertDialog? = null
    private var active = false
    private var inPip = false
    private var enabled = false
    private var language: String? = null
    private var detected: String? = null
    private val timing = CaptionTiming()
    private val windows = LruCache<Long, Window>(16)
    private var requested: Long? = null
    private var recognition: Job? = null
    private var status: String? = null
    private var resumeAfterLoad = false
    private val tick = Runnable { sync() }

    init {
        overlay.applyDeviceInsetsAsMargin(InsetSides.lbr(), SpacingValues.horizontal(R.dimen.grid_unit_x1))
        button.isVisible = true
        button.setOnClickListener {
            if (active && !inPip) select(!enabled, null)
        }
        button.setOnLongClickListener {
            scope.launch {
                val languages = withContext(Dispatchers.IO) { OfflinePacks.supportedSpeechLanguages(context) }
                if (active && !inPip && dialog == null) chooseLanguage(languages)
            }
            true
        }
        player.addListener(this)
    }

    fun setActive(value: Boolean) {
        active = value
        if (!active) dialog?.dismiss()
        sync()
    }

    fun setViewport(controlsVisible: Boolean, pictureInPicture: Boolean) {
        inPip = pictureInPicture
        if (inPip) dialog?.dismiss()
        overlay.textSize = if (inPip) 11f else 18f
        // The viewer may also show the sender's message caption just above the seek bar.
        overlay.translationY = -with(context.resources) {
            when {
                inPip -> getDimension(R.dimen.grid_unit_x1)
                controlsVisible -> getDimension(R.dimen.media_viewer_caption_border_bottom_for_playable_media) +
                    getDimension(R.dimen.media_viewer_caption_max_height)
                else -> getDimension(R.dimen.grid_unit_x2)
            }
        }
        sync()
    }

    fun release() {
        setActive(false)
        player.removeListener(this)
        button.setOnClickListener(null)
        button.setOnLongClickListener(null)
        windows.evictAll()
    }

    private fun chooseLanguage(languages: List<String>) {
        val automatic = detected?.let { context.getString(R.string.offline_captions_detected, displayName(it)) }
            ?: context.getString(R.string.offline_captions_auto)
        val options = listOf(context.getString(R.string.offline_captions_off), automatic) + languages.map(::displayName)
        val selected = when {
            !enabled -> 0
            language == null -> 1
            else -> languages.indexOf(language).let { if (it < 0) -1 else it + 2 }
        }
        dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.offline_captions_title)
            .setNegativeButton(R.string.cancel, null)
            .setSingleChoiceItems(options.toTypedArray(), selected) { picker, index ->
                picker.dismiss()
                if (index != selected) select(index != 0, languages.getOrNull(index - 2))
            }
            .setOnDismissListener { dialog = null }
            .show()
    }

    private fun displayName(code: String): String =
        Locale.forLanguageTag(code).getDisplayLanguage(context.resources.configuration.locales[0])

    private fun select(on: Boolean, code: String?) {
        cancelRequest()
        windows.evictAll()
        enabled = on
        language = code
        detected = null
        button.setImageResource(
            if (on) R.drawable.exo_styled_controls_subtitle_on else R.drawable.exo_styled_controls_subtitle_off,
        )
        button.isSelected = on
        // Hold only the first window. Explicit playback during setup overrides the hold.
        if (on &&
            active &&
            player.playWhenReady &&
            (player.isPlaying || player.playbackState == Player.STATE_BUFFERING)
        ) {
            resumeAfterLoad = true
            player.pause()
        }
        if (!on) resumeIfHeld()
        sync()
    }

    private fun resumeIfHeld() {
        if (!resumeAfterLoad) return
        resumeAfterLoad = false
        if (active &&
            !player.playWhenReady &&
            (player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING)
        ) {
            player.play()
        }
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (player.playWhenReady || events.contains(Player.EVENT_POSITION_DISCONTINUITY)) {
            resumeAfterLoad = false
        }
        sync()
    }

    private fun sync() {
        overlay.removeCallbacks(tick)
        if (!active || !enabled || player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_ENDED) {
            resumeAfterLoad = false
            cancelRequest()
            show(null)
            return
        }
        val position = player.currentPosition
        val start = timing.windowAt(position)
        val next = start + WINDOW_MS
        val current = windows[start]
        if (current?.error != null) {
            Toast.makeText(context, current.error, Toast.LENGTH_LONG).show()
            select(false, null)
            return
        }
        val text = CaptionTiming.textAt(position, windows[start - WINDOW_MS]?.cues, current?.cues, windows[next]?.cues)
        if (current == null && text == null && !inPip) {
            val loading = if (language == null && detected == null) {
                R.string.offline_detecting
            } else {
                R.string.offline_captions_loading
            }
            show(status?.takeIf { requested == start } ?: context.getString(loading))
        } else {
            show(text)
        }
        if (player.isPlaying) overlay.postDelayed(tick, 100)

        val duration = player.duration
        val target = when {
            duration > 0 && start >= duration -> null
            current == null -> start
            next < duration && windows[next] == null -> next
            else -> null
        }
        if (requested != target) {
            cancelRequest()
            if (target != null) request(target, duration)
        }
        if (current != null || target == null) resumeIfHeld()
    }

    private fun show(text: String?) {
        if (text.orEmpty() != overlay.text) overlay.text = text.orEmpty()
        overlay.isVisible = !text.isNullOrEmpty()
    }

    private fun cancelRequest() {
        recognition?.cancel()
        recognition = null
        requested = null
        status = null
    }

    private suspend fun cut(boundary: Long, duration: Long) = timing.cut(boundary, duration) { from, until ->
        withContext(Dispatchers.Default) {
            OfflineSpeech.quietCut(SpeechDecoder.decode(file, from, until), from, boundary)
        }
    }

    private fun request(start: Long, duration: Long) {
        requested = start
        recognition = scope.launch(start = CoroutineStart.LAZY) {
            val window = try {
                val ownedStart = cut(start, duration)
                val ownedEnd = cut(start + WINDOW_MS, duration)
                // A seek near an unknown cut may actually belong to the neighboring window.
                val playing = timing.windowAt(player.currentPosition)
                if (playing != start && windows[playing] == null) {
                    sync()
                    return@launch
                }
                val from = (ownedStart - OVERLAP_MS).coerceAtLeast(0)
                val until = ownedEnd + OVERLAP_MS
                val result = OfflineSpeech.captions(
                    context,
                    file,
                    language ?: detected,
                    from,
                    if (duration > 0) minOf(duration, until) else until,
                ) { message ->
                    ensureActive()
                    status = message
                    if (!inPip && timing.windowAt(player.currentPosition) == start) show(message)
                }
                ensureActive()
                if (language == null && result.language.isNotBlank()) detected = result.language
                Window(CaptionTiming.cues(result.words, ownedStart, ownedEnd))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A failed lookahead must not interrupt captions that are still playing.
                val message = (e as? OfflineLanguageException)?.message
                Window(emptyList(), message ?: context.getString(R.string.offline_captions_failed))
            }
            ensureActive()
            windows.put(start, window)
            requested = null
            status = null
            recognition = null
            sync()
        }
        recognition?.start()
    }

    private data class Window(val cues: List<CaptionWord>, val error: String? = null)
}
