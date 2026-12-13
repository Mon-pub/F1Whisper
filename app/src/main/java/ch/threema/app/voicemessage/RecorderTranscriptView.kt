package ch.threema.app.voicemessage

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Build
import android.text.TextPaint
import android.text.style.CharacterStyle
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.text.buildSpannedString
import androidx.core.text.color
import androidx.core.view.doOnPreDraw
import ch.threema.app.R
import ch.threema.app.offline.LivePreview
import com.google.android.material.color.MaterialColors
import kotlin.math.max
import kotlin.math.roundToInt

/** Only animate the revised suffix. A recognizer can amend the same word several times. */
class RecorderTranscriptView(context: Context, attrs: AttributeSet) : AppCompatTextView(context, attrs) {
    private val partialColor = MaterialColors.getColor(this, R.attr.colorOnSurfaceVariant)
    private val fade = object : CharacterStyle() {
        var amount = 1f
        override fun updateDrawState(tp: TextPaint) {
            tp.alpha = (tp.alpha * amount).roundToInt()
        }
    }
    private val reveal = ValueAnimator.ofFloat(0.25f, 1f).apply {
        duration = 180
        interpolator = DecelerateInterpolator()
        addUpdateListener {
            fade.amount = it.animatedValue as Float
            invalidate()
        }
    }
    private val glide = ValueAnimator().apply {
        duration = 180
        interpolator = DecelerateInterpolator()
        addUpdateListener { scrollTo(0, it.animatedValue as Int) }
    }

    internal fun render(words: LivePreview.Words) {
        val next = words.committed + words.partial
        val previous = text.toString()
        var from = previous.commonPrefixWith(next).length
        // The small rolling preview can lose a prefix as new words arrive.
        if (from == 0 && previous.isNotEmpty()) from = next.lastIndexOf(' ').coerceAtLeast(0)
        reveal.end()
        text = buildSpannedString {
            append(words.committed)
            color(partialColor) { append(words.partial) }
            if (from < length) setSpan(fade, from, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (from < next.length) reveal.start()
        doOnPreDraw {
            val layout = layout ?: return@doOnPreDraw
            val target = (layout.height + paddingTop + paddingBottom - height).coerceAtLeast(0)
            glide.cancel()
            if (target > scrollY && target - scrollY <= height) {
                glide.setIntValues(scrollY, target)
                glide.start()
            } else {
                scrollTo(0, target)
            }
        }
    }

    override fun onDetachedFromWindow() {
        reveal.end()
        glide.cancel()
        super.onDetachedFromWindow()
    }
}

/** Rolling, peak-held microphone levels. Capture never invalidates a View or waits on the UI. */
class MicWaveformView(context: Context, attrs: AttributeSet) : View(context, attrs) {
    private val dp = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MaterialColors.getColor(this@MicWaveformView, R.attr.colorPrimary)
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 3 * dp
    }
    private val levels = FloatArray(200)
    private var head = 0
    private var last = 0L
    private var peak = 0f
    internal var level: (() -> Float)? = null
    internal var recording = false
        set(value) {
            if (value == field) return
            field = value
            last = 0
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val animate = recording && (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || ValueAnimator.areAnimatorsEnabled())
        val now = drawingTime
        if (animate) {
            peak = max(peak, level?.invoke() ?: 0f)
            if (last == 0L || now - last >= 72) {
                head = (head + levels.size - 1) % levels.size
                levels[head] = peak
                peak = 0f
                last = now
            }
            postInvalidateOnAnimation()
        }
        if (layoutDirection == LAYOUT_DIRECTION_RTL) canvas.scale(-1f, 1f, width / 2f, height / 2f)
        val step = 5.5f * dp
        val shift = if (animate) (now - last) / 72f else 0f
        val center = height / 2f
        for (i in levels.indices) {
            val x = width - (i + shift) * step - paint.strokeWidth / 2
            if (x < 0f) break
            val amplitude = levels[(head + i) % levels.size]
            val extent = amplitude * (center - paint.strokeWidth)
            paint.alpha = ((65 + 190 * amplitude) * (x / (32 * dp)).coerceAtMost(1f)).toInt()
            canvas.drawLine(x, center - extent, x, center + extent + 0.1f, paint)
        }
    }
}
