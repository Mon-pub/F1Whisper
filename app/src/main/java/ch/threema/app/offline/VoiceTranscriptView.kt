package ch.threema.app.offline

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.os.Build
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.style.CharacterStyle
import android.text.style.ReplacementSpan
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatImageButton
import androidx.core.animation.doOnEnd
import androidx.core.view.isVisible
import ch.threema.app.R
import java.text.BreakIterator
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt

private val easeOut = PathInterpolator(0.2f, 0f, 0f, 1f)

private fun View.motionEnabled() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
    ValueAnimator.areAnimatorsEnabled()
} else {
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f
}

/** A compact tile inside the audio row's full-sized touch target. */
class VoiceTranscriptButton(context: Context, attrs: AttributeSet) : AppCompatImageButton(context, attrs) {
    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val outline = PathMeasure(
        Path().apply { addRoundRect(-17f, -13f, 17f, 13f, 8f, 8f, Path.Direction.CW) },
        true,
    )
    private val stroke = Path()
    private var expanded = false
    private var fraction = 0f
    private var transition: ValueAnimator? = null
    private var loading = false
    private var progress: Int? = null
    private var phase = 0f

    fun render(open: Boolean, busy: Boolean, percent: Int?, animate: Boolean) {
        loading = open && busy
        progress = percent
        if (expanded != open || !animate) {
            expanded = open
            contentDescription = context.getString(if (open) R.string.voice_transcript_collapse else R.string.voice_transcribe)
            transition?.cancel()
            val target = if (open) 1f else 0f
            if (animate) {
                transition = ValueAnimator.ofFloat(fraction, target).apply {
                    duration = 220
                    interpolator = easeOut
                    addUpdateListener {
                        fraction = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            } else {
                fraction = target
            }
        }
        invalidate()
    }

    fun tick(value: Float) {
        phase = value
        invalidate()
    }

    override fun onDetachedFromWindow() {
        transition?.end()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val save = canvas.save()
        canvas.translate(width / 2f, height / 2f)
        val scale = density * if (isPressed) 0.94f else 1f
        canvas.scale(if (layoutDirection == LAYOUT_DIRECTION_RTL) -scale else scale, scale)
        imageTintList?.let { paint.color = it.getColorForState(drawableState, it.defaultColor) }
        val alpha = paint.alpha
        paint.alpha = (alpha * (0.13f + fraction * 0.05f)).roundToInt()
        paint.style = Paint.Style.FILL
        canvas.drawRoundRect(-17f, -13f, 17f, 13f, 8f, 8f, paint)
        paint.alpha = alpha
        paint.style = Paint.Style.STROKE
        if (loading) {
            paint.strokeWidth = 1.6f
            stroke.rewind()
            val start = if (progress == null) phase else 0f
            val end = start + (progress?.div(100f) ?: 0.28f)
            outline.getSegment(start * outline.length, end * outline.length, stroke, true)
            if (end > 1f) outline.getSegment(0f, (end - 1f) * outline.length, stroke, true)
            canvas.drawPath(stroke, paint)
        }
        // The arrowhead itself becomes the upward chevron. Retract its stem and the T as
        // it turns so there is never a superimposed pair of icons, even when reversing.
        paint.strokeWidth = 2f
        if (fraction < 1f) {
            val t = (1f - 1.5f * fraction).coerceAtLeast(0f)
            paint.alpha = (alpha * t).roundToInt()
            canvas.drawLine(5f - 5f * t, -5f, 5f + 5f * t, -5f, paint)
            canvas.drawLine(5f, -5f, 5f, -5f + 10f * t, paint)
        }
        canvas.translate(-3f * (1f - fraction), -3f * fraction)
        canvas.rotate(-90f * fraction)
        if (fraction < 1f) canvas.drawLine(-8f * (1f - fraction), 0f, 0f, 0f, paint)
        paint.alpha = alpha
        val side = 3.5f + 2.5f * fraction
        stroke.rewind()
        stroke.moveTo(-side, -side)
        stroke.lineTo(0f, 0f)
        stroke.lineTo(-side, side)
        canvas.drawPath(stroke, paint)
        canvas.restoreToCount(save)
    }
}

/** Motion belongs to a visible row, never to the session doing the recognition. */
class VoiceTranscriptView(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    val body by lazy { findViewById<TextView>(R.id.voice_transcript_body) }
    val label by lazy { findViewById<TextView>(R.id.voice_transcript_label) }
    val copy by lazy { findViewById<ImageButton>(R.id.voice_transcript_copy) }
    private lateinit var button: VoiceTranscriptButton
    private var expanded = false
    private var busy = false
    private var resize: ValueAnimator? = null
    private var targetHeight = 0
    private var shownHeight = 0
    private var animateHeight = false
    private var reveal: ValueAnimator? = null
    private val dots = LoadingDots()
    private val ticker = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1250
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            dots.phase = it.animatedFraction
            label.invalidate()
            button.tick(dots.phase)
        }
    }

    fun render(
        action: VoiceTranscriptButton,
        open: Boolean,
        working: Boolean,
        percent: Int?,
        status: String,
        text: String,
        canCopy: Boolean,
        sameMessage: Boolean,
    ) {
        button = action
        val animate = sameMessage && action.isShown && action.isLaidOut && motionEnabled()
        button.render(open, working, percent, animate)
        val opening = open && !expanded
        val closing = !open && expanded
        expanded = open
        busy = open && working && percent == null
        if (!animate) {
            resize?.cancel()
            resize = null
            reveal?.end()
            label.animate().cancel()
            label.alpha = 1f
            alpha = 1f
            animateHeight = false
        }
        if (!open) {
            updateTicker(false)
            if (animate && closing && shownHeight > 0) {
                animateHeight = true
                requestLayout()
            } else if (!animate || closing) {
                clearContent()
            }
            return
        }
        isVisible = true
        animateHeight = animate
        if (opening) requestLayout()
        if (!text.contentEquals(body.text) || !sameMessage) {
            setTranscript(text, animate && !opening)
        }
        if (!status.contentEquals(label.text) || !sameMessage) {
            val hasDots = busy && status.endsWith('…')
            label.text = if (hasDots && motionEnabled()) {
                SpannableString(status).apply {
                    setSpan(dots, length - 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            } else {
                status
            }
            if (animate && !opening && (!working || hasDots)) {
                label.alpha = 0.45f
                label.animate().alpha(1f).setDuration(170).start()
            }
        }
        copy.isVisible = canCopy
        updateTicker(isShown)
    }

    // Measure the children at their real width and height throughout. Clip the parent instead of
    // reflowing/ellipsizing the text or squeezing the playback controls on every frame.
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val target = if (expanded) measuredHeight else 0
        if (!animateHeight) {
            shownHeight = target
            targetHeight = target
        } else if (target != targetHeight) {
            targetHeight = target
            val startAlpha = alpha
            val endAlpha = if (expanded) 1f else 0f
            resize?.cancel()
            resize = ValueAnimator.ofInt(shownHeight, target).apply {
                duration = if (expanded) 260 else 190
                interpolator = easeOut
                addUpdateListener {
                    shownHeight = it.animatedValue as Int
                    alpha = startAlpha + (endAlpha - startAlpha) * it.animatedFraction
                    requestLayout()
                }
                doOnEnd {
                    if (target == 0 && !expanded) clearContent()
                }
                start()
            }
        }
        setMeasuredDimension(measuredWidth, shownHeight)
    }

    private fun clearContent() {
        reveal?.cancel()
        isVisible = false
        body.isVisible = false
        if (body.length() != 0) body.text = null
        if (label.length() != 0) label.text = null
        copy.isVisible = false
        targetHeight = 0
        shownHeight = 0
        alpha = 0f
    }

    private fun setTranscript(text: String, animate: Boolean) {
        reveal?.cancel()
        body.isVisible = text.isNotBlank()
        if (!animate || text.isBlank() || !text.startsWith(body.text)) {
            body.text = text
            return
        }
        // The recognizer appends whole windows. Fade only the new words, preserving shaped text,
        // paragraph direction, and the final line breaks from the very first frame.
        val start = body.length()
        val words = BreakIterator.getWordInstance().apply { setText(text.substring(start)) }
        val spanText = SpannableString(text)
        var position = 0f
        var from = start
        while (from < text.length) {
            val offset = (from - start).toFloat() / (text.length - start)
            val to = start + words.next()
            spanText.setSpan(
                object : CharacterStyle() {
                    override fun updateDrawState(tp: TextPaint) {
                        tp.alpha = (tp.alpha * ((position - offset) * 3f).coerceIn(0f, 1f)).roundToInt()
                    }
                },
                from,
                to,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            from = to
        }
        body.text = spanText
        reveal = ValueAnimator.ofFloat(0f, 1.34f).apply {
            duration = (220L + (text.length - start) * 3L).coerceAtMost(560L)
            interpolator = LinearInterpolator()
            addUpdateListener {
                position = it.animatedValue as Float
                body.invalidate()
            }
            start()
        }
    }

    private fun updateTicker(visible: Boolean) {
        if (visible && busy && motionEnabled()) {
            if (!ticker.isStarted) ticker.start()
        } else {
            ticker.cancel()
        }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        updateTicker(isVisible)
    }

    override fun onDetachedFromWindow() {
        ticker.cancel()
        resize?.end()
        reveal?.end()
        super.onDetachedFromWindow()
    }
}

/** Replace the localized ellipsis in place; no repeated text layout or accessibility announcements. */
private class LoadingDots : ReplacementSpan() {
    var phase = 0f

    override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int =
        paint.textSize.roundToInt()

    override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
        val alpha = paint.alpha
        val unit = paint.textSize / 6f
        repeat(3) { index ->
            val pulse = cos(2 * PI * (phase - index * 0.16)).toFloat()
            paint.alpha = (alpha * (0.68f + 0.32f * pulse)).roundToInt()
            canvas.drawCircle(x + unit * (1 + index * 2), y - unit * (0.85f + 0.35f * pulse), unit * 0.57f, paint)
        }
        paint.alpha = alpha
    }
}
